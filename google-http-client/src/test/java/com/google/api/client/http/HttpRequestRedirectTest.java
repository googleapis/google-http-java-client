/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */

package com.google.api.client.http;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.testing.http.MockHttpTransport;
import com.google.common.base.Charsets;
import com.google.common.io.ByteStreams;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests redirect hardening behavior in {@link HttpRequest}. */
@RunWith(JUnit4.class)
public class HttpRequestRedirectTest {

  private HttpServer originServer;
  private HttpServer targetServer;
  private HttpRequestFactory requestFactory;

  /** Starts two loopback servers on distinct ephemeral ports to simulate cross-origin hops. */
  @Before
  public void setUp() throws IOException {
    originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    targetServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    originServer.start();
    targetServer.start();
    requestFactory = new NetHttpTransport().createRequestFactory();
  }

  /** Stops both loopback servers. */
  @After
  public void tearDown() {
    if (originServer != null) {
      originServer.stop(0);
    }
    if (targetServer != null) {
      targetServer.stop(0);
    }
  }

  @Test
  public void redirect301And302Post_switchesToGetAndDropsBody() throws IOException {
    int[] statusCodes = {
      HttpStatusCodes.STATUS_CODE_MOVED_PERMANENTLY, HttpStatusCodes.STATUS_CODE_FOUND
    };
    for (int statusCode : statusCodes) {
      String path = "/post-" + statusCode;
      RecordingHandler targetHandler = RecordingHandler.ok();
      targetServer.createContext(path, targetHandler);
      originServer.createContext(path, RecordingHandler.redirect(statusCode, targetUrl(path)));

      HttpRequest request =
          requestFactory
              .buildPostRequest(
                  new GenericUrl(originUrl(path)),
                  ByteArrayContent.fromString("text/plain", "secret-body"))
              .setEncoding(new GZipEncoding());
      request
          .getHeaders()
          .setContentType("text/plain")
          .setContentEncoding("gzip")
          .setContentMD5("abc123")
          .setContentRange("bytes 0-10/11");
      HttpResponse response = request.execute();
      try {
        assertEquals(200, response.getStatusCode());
      } finally {
        response.disconnect();
      }

      assertEquals(1, targetHandler.requestCount.get());
      assertEquals(HttpMethods.GET, targetHandler.lastMethod);
      assertEquals("", targetHandler.lastBody);
      assertNull(request.getEncoding());
      assertNull(targetHandler.lastHeaders.getFirst("Content-Type"));
      assertNull(targetHandler.lastHeaders.getFirst("Content-Encoding"));
      assertNull(targetHandler.lastHeaders.getFirst("Content-MD5"));
      assertNull(targetHandler.lastHeaders.getFirst("Content-Range"));
    }
  }

  @Test
  public void redirect301And302PutWithBody_isRefused() throws IOException {
    int[] statusCodes = {
      HttpStatusCodes.STATUS_CODE_MOVED_PERMANENTLY, HttpStatusCodes.STATUS_CODE_FOUND
    };
    for (int statusCode : statusCodes) {
      String path = "/put-" + statusCode;
      RecordingHandler originHandler = RecordingHandler.redirect(statusCode, targetUrl(path));
      RecordingHandler targetHandler = RecordingHandler.ok();
      originServer.createContext(path, originHandler);
      targetServer.createContext(path, targetHandler);

      HttpRequest request =
          requestFactory.buildPutRequest(
              new GenericUrl(originUrl(path)),
              ByteArrayContent.fromString("text/plain", "secret-upload"));
      try {
        request.execute();
        fail("Expected HttpResponseException for refused " + statusCode + " PUT redirect");
      } catch (HttpResponseException expected) {
        assertEquals(statusCode, expected.getStatusCode());
      }

      assertEquals(1, originHandler.requestCount.get());
      assertEquals(0, targetHandler.requestCount.get());
    }
  }

  @Test
  public void redirect307Post_preservesMethodAndBody() throws IOException {
    RecordingHandler finalHandler = RecordingHandler.ok();
    originServer.createContext(
        "/start-307",
        RecordingHandler.redirect(
            HttpStatusCodes.STATUS_CODE_TEMPORARY_REDIRECT, originUrl("/final-307")));
    originServer.createContext("/final-307", finalHandler);

    HttpRequest request =
        requestFactory.buildPostRequest(
            new GenericUrl(originUrl("/start-307")),
            ByteArrayContent.fromString("text/plain", "payload"));
    HttpResponse response = request.execute();
    try {
      assertEquals(200, response.getStatusCode());
    } finally {
      response.disconnect();
    }

    assertEquals(1, finalHandler.requestCount.get());
    assertEquals(HttpMethods.POST, finalHandler.lastMethod);
    assertEquals("payload", finalHandler.lastBody);
  }

  @Test
  public void redirect307CrossOriginPost_preservesBodyAndStripsSensitiveHeaders()
      throws IOException {
    RecordingHandler targetHandler = RecordingHandler.ok();
    originServer.createContext(
        "/cross-307",
        RecordingHandler.redirect(
            HttpStatusCodes.STATUS_CODE_TEMPORARY_REDIRECT, targetUrl("/cross-307")));
    targetServer.createContext("/cross-307", targetHandler);

    HttpRequest request =
        requestFactory.buildPostRequest(
            new GenericUrl(originUrl("/cross-307")),
            ByteArrayContent.fromString("text/plain", "payload"));
    request.getHeaders().setAuthorization("Bearer secret").set("X-Goog-Api-Key", "api-key");

    HttpResponse response = request.execute();
    try {
      assertEquals(200, response.getStatusCode());
    } finally {
      response.disconnect();
    }

    assertEquals(1, targetHandler.requestCount.get());
    assertEquals(HttpMethods.POST, targetHandler.lastMethod);
    assertEquals("payload", targetHandler.lastBody);
    assertNull(targetHandler.lastHeaders.getFirst("Authorization"));
    assertNull(targetHandler.lastHeaders.getFirst("X-Goog-Api-Key"));
  }

  @Test
  public void crossOriginRedirect_stripsSensitiveHeadersAndClearsInterceptor() throws IOException {
    RecordingHandler targetHandler = RecordingHandler.ok();
    originServer.createContext(
        "/cross",
        RecordingHandler.redirect(HttpStatusCodes.STATUS_CODE_FOUND, targetUrl("/cross")));
    targetServer.createContext("/cross", targetHandler);

    HttpRequest request = requestFactory.buildGetRequest(new GenericUrl(originUrl("/cross")));
    new BasicAuthentication("user", "secret").initialize(request);
    request
        .getHeaders()
        .setCookie("session=abc")
        .set("Proxy-Authorization", "Basic cHJveHk6c2VjcmV0")
        .set("Metadata-Flavor", "Google")
        .set("X-Goog-Api-Key", "api-key-secret")
        .set("x-goog-encryption-key", "csek-secret")
        .set("X-Custom-Header", "keep");

    HttpResponse response = request.execute();
    try {
      assertEquals(200, response.getStatusCode());
    } finally {
      response.disconnect();
    }

    assertEquals(1, targetHandler.requestCount.get());
    assertEquals("keep", targetHandler.lastHeaders.getFirst("X-Custom-Header"));
    assertNull(targetHandler.lastHeaders.getFirst("Authorization"));
    assertNull(targetHandler.lastHeaders.getFirst("Cookie"));
    assertNull(targetHandler.lastHeaders.getFirst("Proxy-Authorization"));
    assertNull(targetHandler.lastHeaders.getFirst("Metadata-Flavor"));
    assertNull(targetHandler.lastHeaders.getFirst("X-Goog-Api-Key"));
    assertNull(targetHandler.lastHeaders.getFirst("x-goog-encryption-key"));
  }

  @Test
  public void crossOriginRedirect_clearsUnsuccessfulResponseHandler() throws IOException {
    RecordingHandler targetHandler =
        RecordingHandler.status(HttpStatusCodes.STATUS_CODE_UNAUTHORIZED);
    originServer.createContext(
        "/cross-401",
        RecordingHandler.redirect(HttpStatusCodes.STATUS_CODE_FOUND, targetUrl("/cross-401")));
    targetServer.createContext("/cross-401", targetHandler);

    final AtomicInteger handlerCalls = new AtomicInteger();
    HttpRequest request = requestFactory.buildGetRequest(new GenericUrl(originUrl("/cross-401")));
    request.setUnsuccessfulResponseHandler(
        new HttpUnsuccessfulResponseHandler() {
          @Override
          public boolean handleResponse(
              HttpRequest req, HttpResponse response, boolean supportsRetry) {
            if (response.getStatusCode() != HttpStatusCodes.STATUS_CODE_UNAUTHORIZED) {
              return false;
            }
            handlerCalls.incrementAndGet();
            req.getHeaders().setAuthorization("Bearer refreshed-token");
            return true;
          }
        });

    try {
      request.execute();
      fail("Expected HttpResponseException for 401 response");
    } catch (HttpResponseException expected) {
      assertEquals(HttpStatusCodes.STATUS_CODE_UNAUTHORIZED, expected.getStatusCode());
    }

    assertEquals(0, handlerCalls.get());
    assertEquals(1, targetHandler.requestCount.get());
    assertNull(targetHandler.lastHeaders.getFirst("Authorization"));
  }

  @Test
  public void sameOriginRedirect_preservesGoogleHeaders() throws IOException {
    RecordingHandler finalHandler = RecordingHandler.ok();
    originServer.createContext(
        "/same-start",
        RecordingHandler.redirect(HttpStatusCodes.STATUS_CODE_FOUND, originUrl("/same-end")));
    originServer.createContext("/same-end", finalHandler);

    HttpRequest request = requestFactory.buildGetRequest(new GenericUrl(originUrl("/same-start")));
    request.getHeaders().set("X-Goog-Api-Key", "api-key").set("Metadata-Flavor", "Google");

    HttpResponse response = request.execute();
    try {
      assertEquals(200, response.getStatusCode());
    } finally {
      response.disconnect();
    }

    assertEquals(1, finalHandler.requestCount.get());
    assertEquals("api-key", finalHandler.lastHeaders.getFirst("X-Goog-Api-Key"));
    assertEquals("Google", finalHandler.lastHeaders.getFirst("Metadata-Flavor"));
  }

  @Test
  public void httpsToHttpRedirect_isRefusedWithoutMutatingRequest() throws IOException {
    HttpRequest request =
        new MockHttpTransport()
            .createRequestFactory()
            .buildGetRequest(new GenericUrl("https://example.com/start"));
    new BasicAuthentication("user", "secret").initialize(request);
    request.getHeaders().set("X-Goog-Api-Key", "api-key");

    HttpHeaders responseHeaders = new HttpHeaders().setLocation("http://example.com/downgrade");
    assertFalse(request.handleRedirect(HttpStatusCodes.STATUS_CODE_FOUND, responseHeaders));

    assertEquals("https://example.com/start", request.getUrl().build());
    assertEquals("api-key", request.getHeaders().get("X-Goog-Api-Key"));
    assertNotNull(request.getInterceptor());
  }

  @Test
  public void nonHttpSchemeRedirect_isRefusedWithoutMutatingRequest() throws IOException {
    HttpRequest request =
        new MockHttpTransport()
            .createRequestFactory()
            .buildGetRequest(new GenericUrl("https://example.com/start"));

    HttpHeaders responseHeaders = new HttpHeaders().setLocation("file:///etc/passwd");
    assertFalse(request.handleRedirect(HttpStatusCodes.STATUS_CODE_FOUND, responseHeaders));

    assertEquals("https://example.com/start", request.getUrl().build());
  }

  private String originUrl(String path) {
    return "http://127.0.0.1:" + originServer.getAddress().getPort() + path;
  }

  private String targetUrl(String path) {
    return "http://127.0.0.1:" + targetServer.getAddress().getPort() + path;
  }

  private static final class RecordingHandler implements HttpHandler {
    private final int statusCode;
    private final String location;
    final AtomicInteger requestCount = new AtomicInteger();
    volatile String lastMethod;
    volatile String lastBody;
    volatile Headers lastHeaders;

    private RecordingHandler(int statusCode, String location) {
      this.statusCode = statusCode;
      this.location = location;
    }

    static RecordingHandler ok() {
      return status(HttpStatusCodes.STATUS_CODE_OK);
    }

    static RecordingHandler status(int statusCode) {
      return new RecordingHandler(statusCode, null);
    }

    static RecordingHandler redirect(int statusCode, String location) {
      return new RecordingHandler(statusCode, location);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      requestCount.incrementAndGet();
      lastMethod = exchange.getRequestMethod();
      lastBody = new String(ByteStreams.toByteArray(exchange.getRequestBody()), Charsets.UTF_8);
      Headers copied = new Headers();
      copied.putAll(exchange.getRequestHeaders());
      lastHeaders = copied;

      if (location != null) {
        exchange.getResponseHeaders().set("Location", location);
      }
      byte[] body = "{}".getBytes(Charsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(statusCode, body.length);
      OutputStream out = exchange.getResponseBody();
      try {
        out.write(body);
      } finally {
        out.close();
      }
    }
  }
}

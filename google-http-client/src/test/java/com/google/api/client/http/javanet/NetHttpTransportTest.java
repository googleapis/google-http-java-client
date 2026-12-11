/*
 * Copyright (c) 2012 Google Inc.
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

package com.google.api.client.http.javanet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.google.api.client.http.GenericUrl;
import com.google.api.client.http.HttpResponse;
import com.google.api.client.http.HttpTransport;
import com.google.api.client.testing.http.HttpTesting;
import com.google.api.client.testing.http.javanet.MockHttpURLConnection;
import com.google.api.client.util.ByteArrayStreamingContent;
import com.google.api.client.util.StringUtils;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.security.KeyStore;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Tests {@link NetHttpTransport}.
 *
 * @author Yaniv Inbar
 */
@RunWith(JUnit4.class)
public class NetHttpTransportTest {

  private static final String[] METHODS = {
    "GET", "POST", "HEAD", "OPTIONS", "PUT", "DELETE", "TRACE"
  };

  public void testNotMtlsWithoutClientCert() throws Exception {
    KeyStore trustStore = KeyStore.getInstance("JKS");

    NetHttpTransport transport =
        new NetHttpTransport.Builder().trustCertificates(trustStore).build();
    assertFalse(transport.isMtls());
  }

  @Test
  public void testIsMtlsWithClientCert() throws Exception {
    KeyStore trustStore = KeyStore.getInstance("JKS");
    KeyStore keyStore = KeyStore.getInstance("PKCS12");

    // Load client certificate and private key from secret.p12 file.
    keyStore.load(
        this.getClass()
            .getClassLoader()
            .getResourceAsStream("com/google/api/client/util/secret.p12"),
        "notasecret".toCharArray());

    NetHttpTransport transport =
        new NetHttpTransport.Builder()
            .trustCertificates(trustStore, keyStore, "notasecret")
            .build();
    assertTrue(transport.isMtls());
  }

  @Test
  public void testExecute_mock() throws Exception {
    for (String method : METHODS) {
      boolean isPutOrPost = method.equals("PUT") || method.equals("POST");
      MockHttpURLConnection connection = new MockHttpURLConnection(new URL(HttpTesting.SIMPLE_URL));
      connection.setRequestMethod(method);
      NetHttpRequest request = new NetHttpRequest(connection);
      setContent(request, null, "");
      request.execute();
      assertEquals(isPutOrPost, connection.doOutputCalled());
      setContent(request, null, " ");
      if (isPutOrPost) {
        request.execute();
      } else {
        try {
          request.execute();
          fail("expected " + IllegalArgumentException.class);
        } catch (IllegalArgumentException e) {
          // expected
        }
      }
      assertEquals(isPutOrPost, connection.doOutputCalled());
    }
  }

  @Test
  public void testExecute_methodUnchanged() throws Exception {
    String body = "Arbitrary body";
    byte[] buf = StringUtils.getBytesUtf8(body);
    for (String method : METHODS) {
      HttpURLConnection connection =
          new MockHttpURLConnection(new URL(HttpTesting.SIMPLE_URL))
              .setResponseCode(200)
              .setInputStream(new ByteArrayInputStream(buf));
      connection.setRequestMethod(method);
      NetHttpRequest request = new NetHttpRequest(connection);
      setContent(request, "text/html", "");
      request.execute().getContent().close();
      assertEquals(method, connection.getRequestMethod());
    }
  }

  @Test
  public void testAbruptTerminationIsNoticedWithContentLength() throws Exception {
    String incompleteBody = "" + "Fixed size body test.\r\n" + "Incomplete response.";
    byte[] buf = StringUtils.getBytesUtf8(incompleteBody);
    MockHttpURLConnection connection =
        new MockHttpURLConnection(new URL(HttpTesting.SIMPLE_URL))
            .setResponseCode(200)
            .addHeader("Content-Length", "205")
            .setInputStream(new ByteArrayInputStream(buf));
    connection.setRequestMethod("GET");
    NetHttpRequest request = new NetHttpRequest(connection);
    setContent(request, null, "");
    NetHttpResponse response = (NetHttpResponse) (request.execute());

    InputStream in = response.getContent();
    boolean thrown = false;
    try {
      while (in.read() != -1) {
        // This space is intentionally left blank.
      }
    } catch (IOException ioe) {
      thrown = true;
    }
    assertTrue(thrown);
  }

  @Test
  public void testAbruptTerminationIsNoticedWithContentLengthWithReadToBuf() throws Exception {
    String incompleteBody = "" + "Fixed size body test.\r\n" + "Incomplete response.";
    byte[] buf = StringUtils.getBytesUtf8(incompleteBody);
    MockHttpURLConnection connection =
        new MockHttpURLConnection(new URL(HttpTesting.SIMPLE_URL))
            .setResponseCode(200)
            .addHeader("Content-Length", "205")
            .setInputStream(new ByteArrayInputStream(buf));
    connection.setRequestMethod("GET");
    NetHttpRequest request = new NetHttpRequest(connection);
    setContent(request, null, "");
    NetHttpResponse response = (NetHttpResponse) (request.execute());

    InputStream in = response.getContent();
    boolean thrown = false;
    try {
      while (in.read(new byte[100]) != -1) {
        // This space is intentionally left blank.
      }
    } catch (IOException ioe) {
      thrown = true;
    }
    assertTrue(thrown);
  }

  private void setContent(NetHttpRequest request, String type, String value) throws Exception {
    byte[] bytes = StringUtils.getBytesUtf8(value);
    request.setStreamingContent(new ByteArrayStreamingContent(bytes));
    request.setContentType(type);
    request.setContentLength(bytes.length);
  }

  static class FakeServer implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService executorService;

    public FakeServer(HttpHandler httpHandler) throws IOException {
      this(new InetSocketAddress(0), httpHandler);
    }

    private FakeServer(InetSocketAddress address, HttpHandler httpHandler) throws IOException {
      this.server = HttpServer.create(address, 0);
      this.executorService = Executors.newFixedThreadPool(1);
      server.setExecutor(this.executorService);
      server.createContext("/", httpHandler);
      server.start();
    }

    public int getPort() {
      return server.getAddress().getPort();
    }

    @Override
    public void close() {
      this.server.stop(0);
      this.executorService.shutdownNow();
    }
  }

  @Test(timeout = 10_000L)
  public void testSystemProxyHonoursNonProxyHosts() throws IOException {
    String[] propertyNames = {
      "com.google.api.client.should_use_proxy",
      "https.proxyHost",
      "https.proxyPort",
      "http.nonProxyHosts"
    };
    String[] previousValues = new String[propertyNames.length];
    for (int i = 0; i < propertyNames.length; i++) {
      previousValues[i] = System.getProperty(propertyNames[i]);
    }

    InetSocketAddress loopback = new InetSocketAddress("127.0.0.1", 0);
    try (FakeServer origin = new FakeServer(loopback, respondsWith("origin"));
        FakeServer proxy = new FakeServer(loopback, respondsWith("proxy"))) {
      System.setProperty("com.google.api.client.should_use_proxy", "true");
      System.setProperty("https.proxyHost", "127.0.0.1");
      System.setProperty("https.proxyPort", Integer.toString(proxy.getPort()));

      Proxy explicitProxy =
          new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", origin.getPort()));
      NetHttpTransport.Builder builder = new NetHttpTransport.Builder().setProxy(explicitProxy);
      for (NetHttpTransport transport :
          new NetHttpTransport[] {new NetHttpTransport(), builder.build()}) {
        System.setProperty("http.nonProxyHosts", "*.internal.invalid||127.*");
        assertEquals("origin", getBody(transport, "127.0.0.1", origin.getPort()));
        assertEquals("proxy", getBody(transport, "localhost", origin.getPort()));
        System.clearProperty("http.nonProxyHosts");
        assertEquals("proxy", getBody(transport, "127.0.0.1", origin.getPort()));
      }

      System.clearProperty("com.google.api.client.should_use_proxy");
      System.setProperty("http.nonProxyHosts", "*");
      assertEquals("proxy", getBody(builder.build(), "127.0.0.1", origin.getPort()));
      assertEquals(
          "origin",
          getBody(
              new NetHttpTransport.Builder().setProxy(explicitProxy).build(),
              "127.0.0.1",
              proxy.getPort()));
    } finally {
      for (int i = 0; i < propertyNames.length; i++) {
        if (previousValues[i] == null) {
          System.clearProperty(propertyNames[i]);
        } else {
          System.setProperty(propertyNames[i], previousValues[i]);
        }
      }
    }
  }

  private static String getBody(NetHttpTransport transport, String host, int port)
      throws IOException {
    GenericUrl url = new GenericUrl("http://" + host + ":" + port + "/");
    HttpResponse response =
        transport
            .createRequestFactory()
            .buildGetRequest(url)
            .setConnectTimeout(2000)
            .setReadTimeout(2000)
            .execute();
    try {
      return response.parseAsString();
    } finally {
      response.disconnect();
    }
  }

  private static HttpHandler respondsWith(final String body) {
    return new HttpHandler() {
      @Override
      public void handle(HttpExchange exchange) throws IOException {
        byte[] bytes = StringUtils.getBytesUtf8(body);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
          out.write(bytes);
        }
      }
    };
  }

  @Test(timeout = 10_000L)
  public void testDisconnectShouldNotWaitToReadResponse() throws IOException {
    // This handler waits for 100s before returning writing content. The test should
    // timeout if disconnect waits for the response before closing the connection.
    final HttpHandler handler =
        new HttpHandler() {
          @Override
          public void handle(HttpExchange httpExchange) throws IOException {
            byte[] response = httpExchange.getRequestURI().toString().getBytes();
            httpExchange.sendResponseHeaders(200, response.length);
            try (OutputStream out = httpExchange.getResponseBody()) {
              byte[] firstByte = new byte[] {0x01};
              out.write(firstByte);
              out.flush();

              // Sleep for longer than the test timeout
              try {
                Thread.sleep(100_000);
              } catch (InterruptedException e) {
                throw new IOException("interrupted", e);
              }
              out.write(response);
            }
          }
        };

    try (FakeServer server = new FakeServer(handler)) {
      HttpTransport transport = new NetHttpTransport();
      GenericUrl testUrl = new GenericUrl("http://localhost/foo//bar");
      testUrl.setPort(server.getPort());
      HttpResponse response = transport.createRequestFactory().buildGetRequest(testUrl).execute();
      response.disconnect();
    }
  }

  @Test
  public void testBuilderDefaultSslSocketConfiguratorIsNull() {
    NetHttpTransport.Builder builder = new NetHttpTransport.Builder();
    assertNull(builder.sslSocketConfigurator);
  }

  @Test
  public void testBuilderConfigureSslSocketConfigurator() {
    SslSocketConfigurator customConfigurator =
        new SslSocketConfigurator() {
          @Override
          public void configure(SSLSocket socket) {}
        };
    NetHttpTransport.Builder builder =
        new NetHttpTransport.Builder().setSslSocketConfigurator(customConfigurator);
    assertEquals(customConfigurator, builder.sslSocketConfigurator);
  }

  @Test
  public void testResolveSslSocketFactoryWithDefault() {
    NetHttpTransport.Builder builder = new NetHttpTransport.Builder();
    SSLSocketFactory factory = builder.resolveSslSocketFactory();
    assertNull(factory);
  }

  @Test
  public void testResolveSslSocketFactoryWithCustom() {
    SslSocketConfigurator customConfigurator =
        new SslSocketConfigurator() {
          @Override
          public void configure(SSLSocket socket) {}
        };
    NetHttpTransport.Builder builder =
        new NetHttpTransport.Builder().setSslSocketConfigurator(customConfigurator);
    SSLSocketFactory factory = builder.resolveSslSocketFactory();
    assertTrue(factory instanceof ConfigurableSSLSocketFactory);
  }

  @Test
  public void testCreateDefaultSslSocketFactory() {
    NetHttpTransport.Builder builder = new NetHttpTransport.Builder();
    SSLSocketFactory factory = builder.createDefaultSslSocketFactory();
    assertNotNull(factory);
  }

  @Test
  public void testCreateDefaultSslSocketFactory_invalidProviderFailsFast() {
    Provider invalidProvider =
        new Provider("MockInvalidProvider", 1.0, "For testing") {
          private static final long serialVersionUID = 1L;
        };
    NetHttpTransport.Builder builder =
        new NetHttpTransport.Builder().setSecurityProvider(invalidProvider);
    try {
      builder.createDefaultSslSocketFactory();
      fail("Expected IllegalStateException");
    } catch (IllegalStateException e) {
      assertEquals("Failed to initialize SSLSocketFactory.", e.getMessage());
      assertTrue(e.getCause() instanceof NoSuchAlgorithmException);
    }
  }
}

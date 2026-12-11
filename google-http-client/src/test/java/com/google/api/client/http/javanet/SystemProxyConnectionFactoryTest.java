/*
 * Copyright (c) 2026 Google Inc.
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

import com.google.api.client.testing.http.javanet.MockHttpURLConnection;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests the proxy choice in {@link SystemProxyConnectionFactory}. */
@RunWith(JUnit4.class)
public class SystemProxyConnectionFactoryTest {
  private static final Proxy PROXY =
      new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.invalid", 8080));
  private static final String NON_PROXY_HOSTS = "http.nonProxyHosts";

  private String previousNonProxyHosts;

  @Before
  public void saveNonProxyHosts() {
    previousNonProxyHosts = System.getProperty(NON_PROXY_HOSTS);
  }

  @After
  public void restoreNonProxyHosts() {
    if (previousNonProxyHosts == null) {
      System.clearProperty(NON_PROXY_HOSTS);
    } else {
      System.setProperty(NON_PROXY_HOSTS, previousNonProxyHosts);
    }
  }

  @Test
  public void testNonProxyHostsMatchesHostNamesAndWildcards() throws IOException {
    System.setProperty(NON_PROXY_HOSTS, "exact.example||*.internal.example|build-*|*middle*");
    ConnectionFactory factory = new SystemProxyConnectionFactory(PROXY);

    assertProxy(factory, "http://EXACT.example/", Proxy.NO_PROXY);
    assertProxy(factory, "https://api.internal.example/", Proxy.NO_PROXY);
    assertProxy(factory, "http://build-agent.example/", Proxy.NO_PROXY);
    assertProxy(factory, "https://has-middle-here.example/", Proxy.NO_PROXY);
    assertProxy(factory, "https://notinternal.example/", PROXY);
    assertProxy(factory, "http://exactXexample/", PROXY);
  }

  @Test
  public void testNonProxyHostsAcceptsIpv6AndStar() throws IOException {
    ConnectionFactory factory = new SystemProxyConnectionFactory(PROXY);
    System.setProperty(NON_PROXY_HOSTS, "[::1]");
    assertProxy(factory, "https://[::1]/", Proxy.NO_PROXY);
    System.setProperty(NON_PROXY_HOSTS, "*");
    assertProxy(factory, "http://example.test/", Proxy.NO_PROXY);
  }

  @Test
  public void testEmptyExclusionsKeepSystemProxy() throws IOException {
    ConnectionFactory factory = new SystemProxyConnectionFactory(PROXY);
    System.clearProperty(NON_PROXY_HOSTS);
    assertProxy(factory, "http://127.0.0.1/", PROXY);
    System.setProperty(NON_PROXY_HOSTS, "||");
    assertProxy(factory, "http://127.0.0.1/", PROXY);
    System.setProperty(NON_PROXY_HOSTS, "");
    assertProxy(factory, "http://127.0.0.1/", PROXY);
  }

  @Test
  public void testNonProxyHostsKeepsDistinctUnicodeNamesSeparate() throws IOException {
    System.setProperty(NON_PROXY_HOSTS, "s\u0131te.example");
    assertProxy(new SystemProxyConnectionFactory(PROXY), "https://SITE.example/", PROXY);
  }

  private static void assertProxy(ConnectionFactory factory, String address, final Proxy expected)
      throws IOException {
    URL url =
        new URL(
            null,
            address,
            new URLStreamHandler() {
              @Override
              protected URLConnection openConnection(URL url) {
                throw new AssertionError("Expected an explicit proxy choice");
              }

              @Override
              protected URLConnection openConnection(URL url, Proxy proxy) {
                assertEquals(expected, proxy);
                return new MockHttpURLConnection(url);
              }
            });
    factory.openConnection(url);
  }
}

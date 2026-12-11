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

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.util.Locale;
import java.util.regex.Pattern;

/** Opens connections for the proxy configured through system properties. */
final class SystemProxyConnectionFactory implements ConnectionFactory {
  private final Proxy proxy;
  private volatile NonProxyHosts exclusions = new NonProxyHosts("");

  SystemProxyConnectionFactory(Proxy proxy) {
    this.proxy = proxy;
  }

  @Override
  public HttpURLConnection openConnection(URL url) throws IOException {
    String configuredHosts;
    try {
      configuredHosts = System.getProperty("http.nonProxyHosts", "");
    } catch (SecurityException denied) {
      // A denied property lookup must still use the configured proxy.
      configuredHosts = "";
    }
    NonProxyHosts current = exclusions;
    if (!current.configuredHosts.equals(configuredHosts)) {
      // Re-read the property on each connection, and compile only when its value changes.
      current = new NonProxyHosts(configuredHosts);
      exclusions = current;
    }
    return (HttpURLConnection)
        url.openConnection(current.matches(url.getHost()) ? Proxy.NO_PROXY : proxy);
  }

  private static final class NonProxyHosts {
    private final String configuredHosts;
    private final Pattern pattern;

    NonProxyHosts(String configuredHosts) {
      this.configuredHosts = configuredHosts;
      this.pattern = compile(configuredHosts);
    }

    boolean matches(String host) {
      return pattern != null && pattern.matcher(host.toLowerCase(Locale.ROOT)).matches();
    }

    private static Pattern compile(String configuredHosts) {
      StringBuilder pattern = new StringBuilder();
      for (String host : configuredHosts.toLowerCase(Locale.ROOT).split("\\|")) {
        if (host.isEmpty()) {
          continue;
        }
        if (host.equals("*")) {
          return Pattern.compile(".*");
        }
        if (pattern.length() > 0) {
          pattern.append('|');
        }
        int start = host.startsWith("*") ? 1 : 0;
        int end = host.endsWith("*") ? host.length() - 1 : host.length();
        if (start > 0) {
          pattern.append(".*");
        }
        pattern.append(Pattern.quote(host.substring(start, end)));
        if (end < host.length()) {
          pattern.append(".*");
        }
      }
      return pattern.length() == 0 ? null : Pattern.compile(pattern.toString());
    }
  }
}

package dev.orderhub.rest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

class RestServerClientTest {

  private static final Set<String> PROXIES = Set.of("10.0.0.1", "10.0.0.2");

  @Test
  void withoutATrustedProxyTheHeaderIsIgnored() {
    assertThat(RestServer.clientAddress("203.0.113.9", "1.2.3.4", PROXIES))
        .isEqualTo("203.0.113.9");
    assertThat(RestServer.clientAddress("203.0.113.9", "1.2.3.4", Set.of()))
        .isEqualTo("203.0.113.9");
  }

  @Test
  void aTrustedProxyNamesTheRealClientFromTheRight() {
    assertThat(RestServer.clientAddress("10.0.0.1", "198.51.100.7", PROXIES))
        .isEqualTo("198.51.100.7");
    // Ein gefaelschter Eintrag links wird ignoriert, der Proxy haengt die echte Adresse rechts an.
    assertThat(RestServer.clientAddress("10.0.0.1", "6.6.6.6, 198.51.100.7", PROXIES))
        .isEqualTo("198.51.100.7");
    assertThat(RestServer.clientAddress("10.0.0.1", "198.51.100.7, 10.0.0.2", PROXIES))
        .isEqualTo("198.51.100.7");
  }

  @Test
  void anEmptyOrAllTrustedHeaderFallsBackToTheConnectionAddress() {
    assertThat(RestServer.clientAddress("10.0.0.1", null, PROXIES)).isEqualTo("10.0.0.1");
    assertThat(RestServer.clientAddress("10.0.0.1", " ", PROXIES)).isEqualTo("10.0.0.1");
    assertThat(RestServer.clientAddress("10.0.0.1", "10.0.0.2", PROXIES)).isEqualTo("10.0.0.1");
    assertThat(RestServer.clientAddress("10.0.0.1", "x".repeat(200), PROXIES))
        .isEqualTo("10.0.0.1");
  }
}

package com.omnisupport.core;

import com.sun.net.httpserver.HttpServer;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SecurityConfigTest {

    private HttpServer jwksServer;

    @AfterEach
    void stopJwksServer() {
        if (jwksServer != null) jwksServer.stop(0);
    }

    @Test
    void jwtDecoderAcceptsOnlyExpectedSupabaseIssuer() throws Exception {
        ECKey signingKey = new ECKeyGenerator(Curve.P_256).keyID("test-key").generate();
        String jwks = new com.nimbusds.jose.jwk.JWKSet(signingKey.toPublicJWK()).toString();
        jwksServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwksServer.createContext("/jwks", exchange -> respondWithJwks(exchange, jwks));
        jwksServer.start();

        String jwksUri = "http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/jwks";
        String expectedIssuer = "https://example.supabase.co/auth/v1";
        JwtDecoder decoder = new SecurityConfig().jwtDecoder(jwksUri, expectedIssuer);

        assertEquals(expectedIssuer, decoder.decode(signedToken(signingKey, expectedIssuer)).getIssuer().toString());
        assertThrows(JwtValidationException.class,
                () -> decoder.decode(signedToken(signingKey, "https://other.example/auth/v1")));
    }

    @Test
    void corsAllowsOnlyExplicitHttpOriginsAndRejectsWildcards() {
        CorsConfigurationSource source = new SecurityConfig()
                .corsConfigurationSource("http://localhost:5173,https://support.example.com");
        CorsConfiguration configuration = source.getCorsConfiguration(
                new MockHttpServletRequest("GET", "/api/organizations"));

        assertEquals(List.of("http://localhost:5173", "https://support.example.com"),
                configuration.getAllowedOrigins());
        assertThrows(IllegalStateException.class,
                () -> new SecurityConfig().corsConfigurationSource("https://*.example.com"));
        assertThrows(IllegalStateException.class,
                () -> new SecurityConfig().corsConfigurationSource("https://support.example.com/path"));
    }

    private static String signedToken(ECKey signingKey, String issuer) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject("test-user")
                .issueTime(new Date())
                .expirationTime(new Date(System.currentTimeMillis() + 60_000))
                .build();
        SignedJWT token = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(signingKey.getKeyID()).build(), claims);
        token.sign(new ECDSASigner(signingKey));
        return token.serialize();
    }

    private static void respondWithJwks(com.sun.net.httpserver.HttpExchange exchange, String jwks)
            throws IOException {
        byte[] body = jwks.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(body);
        }
    }
}

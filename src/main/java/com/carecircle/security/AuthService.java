package com.carecircle.security;

import com.carecircle.config.JwtProperties;
import com.carecircle.domain.user.RefreshToken;
import com.carecircle.domain.user.RefreshTokenRepository;
import com.carecircle.domain.user.User;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    private final RefreshTokenRepository refreshTokenRepository;
    private final JwtService jwtService;
    private final JwtProperties jwtProperties;

    @Value("${app.cookie.secure:false}")
    private boolean cookieSecure;

    @Value("${app.cookie.same-site:Lax}")
    private String cookieSameSite;

    @Value("${app.cookie.domain:}")
    private String cookieDomain;

    @Transactional
    public void refresh(String rawRefreshToken, HttpServletResponse response) {
        String tokenHash = hashToken(rawRefreshToken);

        RefreshToken storedToken = refreshTokenRepository
                .findByTokenHash(tokenHash)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.UNAUTHORIZED, "Invalid refresh token"));

        if (!storedToken.isValid()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                    "Refresh token expired or revoked. Please log in again.");
        }

        User user = storedToken.getUser();
        refreshTokenRepository.revokeAllByUserId(user.getId());

        UUID orgId = (user.getOrganization() != null)
                ? user.getOrganization().getId()
                : null;

        String newAccessToken  = jwtService.generateAccessToken(
                user.getId(), user.getEmail(), user.getRole().name(), orgId);
        String newRawRefresh   = jwtService.generateRefreshToken(user.getId());
        String newHash         = hashToken(newRawRefresh);

        refreshTokenRepository.save(RefreshToken.builder()
                .user(user)
                .tokenHash(newHash)
                .expiresAt(Instant.now().plusMillis(jwtProperties.getRefreshExpiryMs()))
                .isRevoked(false)
                .build());

        setAccessTokenCookie(response, newAccessToken);
        setRefreshTokenCookie(response, newRawRefresh);

        log.info("Token rotation complete — user: {}", user.getEmail());
    }

    @Transactional
    public void logout(String rawRefreshToken, UUID currentUserId, HttpServletResponse response) {
        boolean revoked = false;
        if (rawRefreshToken != null && !rawRefreshToken.isBlank()) {
            String tokenHash = hashToken(rawRefreshToken);
            var tokenOpt = refreshTokenRepository.findByTokenHash(tokenHash);
            if (tokenOpt.isPresent()) {
                refreshTokenRepository.revokeAllByUserId(tokenOpt.get().getUser().getId());
                revoked = true;
            }
        }
        if (!revoked && currentUserId != null) {
            refreshTokenRepository.revokeAllByUserId(currentUserId);
        }
        clearCookie(response, "access_token",  "/");
        clearCookie(response, "refresh_token", "/api/v1/auth");
        // Also clear legacy cookie path from earlier sessions
        clearCookie(response, "refresh_token", "/api/v1/auth/refresh");
    }

    private void setAccessTokenCookie(HttpServletResponse response, String token) {
        ResponseCookie.ResponseCookieBuilder c = ResponseCookie.from("access_token", token)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite(cookieSameSite)
                .path("/")
                .maxAge(jwtProperties.getExpiryMs() / 1000);
        if (cookieDomain != null && !cookieDomain.isBlank()) {
            c.domain(cookieDomain);
        }
        response.addHeader(HttpHeaders.SET_COOKIE, c.build().toString());
    }

    private void setRefreshTokenCookie(HttpServletResponse response, String token) {
        ResponseCookie.ResponseCookieBuilder c = ResponseCookie.from("refresh_token", token)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite(cookieSameSite)
                .path("/api/v1/auth")
                .maxAge(jwtProperties.getRefreshExpiryMs() / 1000);
        if (cookieDomain != null && !cookieDomain.isBlank()) {
            c.domain(cookieDomain);
        }
        response.addHeader(HttpHeaders.SET_COOKIE, c.build().toString());
    }

    private void clearCookie(HttpServletResponse response, String name, String path) {
        ResponseCookie.ResponseCookieBuilder c = ResponseCookie.from(name, "")
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite(cookieSameSite)
                .path(path)
                .maxAge(0);
        if (cookieDomain != null && !cookieDomain.isBlank()) {
            c.domain(cookieDomain);
        }
        response.addHeader(HttpHeaders.SET_COOKIE, c.build().toString());
    }

    private String hashToken(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }
}

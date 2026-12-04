package com.carecircle.security;

import com.carecircle.config.JwtProperties;
import com.carecircle.domain.user.RefreshToken;
import com.carecircle.domain.user.RefreshTokenRepository;
import com.carecircle.domain.user.User;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationSuccessHandler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class OAuth2SuccessHandler extends SimpleUrlAuthenticationSuccessHandler {

    private final JwtService jwtService;
    private final JwtProperties jwtProperties;
    private final RefreshTokenRepository refreshTokenRepository;

    @Value("${app.frontend-url:http://localhost:3000}")
    private String frontendUrl;

    @Value("${app.cookie.secure:false}")
    private boolean cookieSecure;

    @Value("${app.cookie.same-site:Lax}")
    private String cookieSameSite;

    @Value("${app.cookie.domain:}")
    private String cookieDomain;

    @Override
    @Transactional
    public void onAuthenticationSuccess(HttpServletRequest request,
                                        HttpServletResponse response,
                                        Authentication authentication) throws IOException {

        CareCircleOAuth2User oAuth2User = (CareCircleOAuth2User) authentication.getPrincipal();
        User user = oAuth2User.getUser();

        UUID orgId = (user.getOrganization() != null)
                ? user.getOrganization().getId()
                : null;

        String accessToken  = jwtService.generateAccessToken(user.getId(), user.getEmail(), user.getRole().name(), orgId);
        String refreshToken = jwtService.generateRefreshToken(user.getId());
        String tokenHash    = hashToken(refreshToken);

        refreshTokenRepository.revokeAllByUserId(user.getId());

        RefreshToken savedToken = RefreshToken.builder()
                .user(user)
                .tokenHash(tokenHash)
                .expiresAt(Instant.now().plusMillis(jwtProperties.getRefreshExpiryMs()))
                .isRevoked(false)
                .build();
        refreshTokenRepository.save(savedToken);

        ResponseCookie.ResponseCookieBuilder accessBuilder = ResponseCookie.from("access_token", accessToken)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite(cookieSameSite)
                .path("/")
                .maxAge(jwtProperties.getExpiryMs() / 1000);
        if (cookieDomain != null && !cookieDomain.isBlank()) {
            accessBuilder.domain(cookieDomain);
        }
        response.addHeader(HttpHeaders.SET_COOKIE, accessBuilder.build().toString());

        ResponseCookie.ResponseCookieBuilder refreshBuilder = ResponseCookie.from("refresh_token", refreshToken)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite(cookieSameSite)
                .path("/api/v1/auth/refresh")
                .maxAge(jwtProperties.getRefreshExpiryMs() / 1000);
        if (cookieDomain != null && !cookieDomain.isBlank()) {
            refreshBuilder.domain(cookieDomain);
        }
        response.addHeader(HttpHeaders.SET_COOKIE, refreshBuilder.build().toString());

        log.info("Login success — user: {}, role: {}", user.getEmail(), user.getRole());

        String baseUrl = frontendUrl.endsWith("/")
                ? frontendUrl.substring(0, frontendUrl.length() - 1)
                : frontendUrl;

        String redirectUrl = switch (user.getRole()) {
            case SUPER_ADMIN -> baseUrl + "/superadmin";
            default          -> baseUrl + "/dashboard";
        };

        getRedirectStrategy().sendRedirect(request, response, redirectUrl);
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

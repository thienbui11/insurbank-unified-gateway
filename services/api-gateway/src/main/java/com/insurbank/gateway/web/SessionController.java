package com.insurbank.gateway.web;

import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/me}: trang web hỏi "ai đang đăng nhập, có scope gì" để hiện nút Duyệt cho người có
 * {@code claims:approve}. Chỉ trả tên, mã người dùng và scope, không bao giờ trả token.
 *
 * <p>{@code subject} là claim {@code sub}, đúng giá trị Policy ghi vào {@code submittedBy}. Trang web so hai giá trị để
 * báo trước cho người nộp rằng họ không quyết định được hồ sơ của chính mình (ADR-0022).
 *
 * <p>Ẩn nút chỉ là giao diện: Policy vẫn tự kiểm scope trên token khi nhận {@code POST .../review}.
 */
@RestController
class SessionController {

    private static final String SCOPE_PREFIX = "SCOPE_";

    @GetMapping("/api/me")
    SessionView me(Authentication authentication) {
        List<String> scopes = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(authority -> authority.startsWith(SCOPE_PREFIX))
                .map(authority -> authority.substring(SCOPE_PREFIX.length()))
                .sorted()
                .toList();
        return new SessionView(username(authentication), subject(authentication), scopes);
    }

    private static String username(Authentication authentication) {
        String preferred = null;
        if (authentication.getPrincipal() instanceof OidcUser user) {
            preferred = user.getPreferredUsername();
        } else if (authentication instanceof JwtAuthenticationToken jwt) {
            preferred = jwt.getToken().getClaimAsString("preferred_username");
        }
        return preferred != null ? preferred : authentication.getName();
    }

    /** Đọc thẳng claim {@code sub}: {@code getName()} đổi theo cấu hình {@code user-name-attribute}. */
    private static String subject(Authentication authentication) {
        if (authentication.getPrincipal() instanceof OidcUser user) {
            return user.getSubject();
        }
        return authentication instanceof JwtAuthenticationToken jwt ? jwt.getToken().getSubject() : null;
    }

    /** @param scopes scope OAuth2 của phiên, VD {@code claims:submit}, {@code claims:approve} */
    record SessionView(String username, String subject, List<String> scopes) {}
}

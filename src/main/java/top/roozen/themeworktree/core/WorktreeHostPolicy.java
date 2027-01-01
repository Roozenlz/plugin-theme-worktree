package top.roozen.themeworktree.core;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import run.halo.app.core.user.service.RoleService;
import top.roozen.themeworktree.config.WorktreePluginSettings;

@Component
@RequiredArgsConstructor
public class WorktreeHostPolicy {

    private static final String MANAGE_UI_PERMISSION = "plugin:theme-worktree:manage";

    private final RoleService roleService;

    public Mono<Boolean> isAllowed(ServerWebExchange exchange, WorktreePluginSettings settings) {
        if (exchange == null || settings == null || !settings.getBasic().isEnabled()) {
            return Mono.just(false);
        }
        String host = extractHost(exchange);
        var security = settings.getSecurity();

        if (isLoopbackOrLocalhost(host) && security.isAllowLocalhostAnonymous()) {
            return Mono.just(true);
        }
        if (matchesExtraAllowedHosts(host, security.parsedExtraAllowedHosts())) {
            return Mono.just(true);
        }
        if (!security.isAllowRemoteAdminPreview()) {
            return Mono.just(false);
        }
        return isAdminOrManager();
    }

    public static String extractHost(ServerWebExchange exchange) {
        String hostHeader = exchange.getRequest().getHeaders().getFirst("Host");
        String raw = StringUtils.isNotBlank(hostHeader)
            ? hostHeader
            : exchange.getRequest().getURI().getHost();
        if (StringUtils.isBlank(raw)) {
            return "";
        }
        raw = raw.trim().toLowerCase(Locale.ROOT);
        if (raw.startsWith("[")) {
            int end = raw.indexOf(']');
            return end > 0 ? raw.substring(0, end + 1) : raw;
        }
        int colon = raw.indexOf(':');
        return colon > 0 ? raw.substring(0, colon) : raw;
    }

    public static boolean isLoopbackOrLocalhost(String host) {
        if (StringUtils.isBlank(host)) {
            return false;
        }
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("localhost")
            || h.endsWith(".localhost")
            || h.equals("127.0.0.1")
            || h.equals("[::1]")
            || h.equals("::1");
    }

    public static String extractLocalhostSubdomainSlug(String host) {
        if (StringUtils.isBlank(host)) {
            return null;
        }
        String h = host.toLowerCase(Locale.ROOT);
        if (!h.endsWith(".localhost")) {
            return null;
        }
        String sub = h.substring(0, h.length() - ".localhost".length());
        if (StringUtils.isBlank(sub)) {
            return null;
        }
        // Take the leftmost DNS label when nested
        int dot = sub.lastIndexOf('.');
        return dot >= 0 ? sub.substring(dot + 1) : sub;
    }

    public static boolean matchesExtraAllowedHosts(String host, Collection<String> patterns) {
        if (StringUtils.isBlank(host) || patterns == null || patterns.isEmpty()) {
            return false;
        }
        String h = host.toLowerCase(Locale.ROOT);
        for (String pattern : patterns) {
            if (StringUtils.isBlank(pattern)) {
                continue;
            }
            String p = pattern.trim().toLowerCase(Locale.ROOT);
            if (p.startsWith("*.")) {
                String suffix = p.substring(1); // includes leading dot
                if (h.endsWith(suffix) && h.length() > suffix.length()) {
                    return true;
                }
            } else if (h.equals(p)) {
                return true;
            }
        }
        return false;
    }

    private Mono<Boolean> isAdminOrManager() {
        return ReactiveSecurityContextHolder.getContext()
            .map(SecurityContext::getAuthentication)
            .filter(Authentication::isAuthenticated)
            .filter(auth -> !"anonymousUser".equals(auth.getName()))
            .flatMap(auth -> {
                var authorities = auth.getAuthorities().stream()
                    .map(a -> a.getAuthority().startsWith("ROLE_")
                        ? a.getAuthority().substring("ROLE_".length())
                        : a.getAuthority())
                    .toList();
                if (authorities.contains("super-role")) {
                    return Mono.just(true);
                }
                return roleService.contains(authorities, Set.of(MANAGE_UI_PERMISSION, "role-template-manage-themes"))
                    .defaultIfEmpty(false);
            })
            .defaultIfEmpty(false);
    }
}

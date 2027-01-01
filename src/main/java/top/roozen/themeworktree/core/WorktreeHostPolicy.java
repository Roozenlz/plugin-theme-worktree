package top.roozen.themeworktree.core;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.server.context.ServerSecurityContextRepository;
import org.springframework.security.web.server.context.WebSessionServerSecurityContextRepository;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.AnonymousUserConst;
import run.halo.app.infra.SystemSetting;
import top.roozen.themeworktree.config.WorktreePluginSettings;

@Component
public class WorktreeHostPolicy {

    public static final String PLUGIN_MANAGE_ROLE_NAME = "role-template-theme-worktree-manage";
    public static final String THEME_MANAGE_ROLE_NAME = "role-template-manage-themes";
    public static final String SUPER_ROLE_NAME = "super-role";

    private static final String ROLE_PREFIX = "ROLE_";
    private static final String IPv4_PATTERN_STR = "\\d{1,3}(\\.\\d{1,3}){3}";
    private static final Pattern IPv4_LITERAL = Pattern.compile(IPv4_PATTERN_STR);
    private static final Pattern IPv6_LITERAL = Pattern.compile("[0-9a-fA-F:%]+");
    private static final Pattern FOR_PARAM = Pattern.compile("(?:^|[;,\\s])for\\s*=\\s*([^;,\\s]+)", Pattern.CASE_INSENSITIVE);
    private static final long PREVIEW_RULE_CACHE_TTL_MILLIS = 3_000L;

    private final RoleService roleService;
    private final ReactiveExtensionClient client;
    private final ServerSecurityContextRepository securityContextRepository;
    private final AtomicReference<CachedPreviewRule> previewRuleCache = new AtomicReference<>();

    private record CachedPreviewRule(boolean disabled, long expiresAtMillis) {
    }

    public WorktreeHostPolicy(
        RoleService roleService,
        ReactiveExtensionClient client,
        ObjectProvider<ServerSecurityContextRepository> securityContextRepositoryProvider
    ) {
        this.roleService = roleService;
        this.client = client;
        ServerSecurityContextRepository provided = securityContextRepositoryProvider != null
            ? securityContextRepositoryProvider.getIfAvailable()
            : null;
        // Fallback to WebSessionServerSecurityContextRepository so session-authenticated Halo admins
        // still resolve before Spring Security's WebFilterChainProxy (-100) runs.
        this.securityContextRepository = provided != null
            ? provided
            : new WebSessionServerSecurityContextRepository();
    }

    /**
     * Evaluate whether the current request may use worktree routing or the frontend switcher.
     *
     * <p>Source-of-trust rules:
     * <ul>
     *   <li>Host is always taken from the request {@code Host} header (or request URI host), never
     *       {@code X-Forwarded-Host} or {@code Forwarded: host=}.</li>
     *   <li>For loopback/localhost Host with anonymous access enabled, both the socket remote address
     *       and any {@code Forwarded} / {@code X-Forwarded-For} client addresses must be loopback or
     *       private/link-local (so Docker bridge port forwarding works while public or proxied-public
     *       clients fail closed). Missing remoteAddress fails closed.</li>
     *   <li>System {@code ThemeRouteRules.disableThemePreview} is respected for non-theme-managers.</li>
     *   <li>Remote hosts are fail-closed unless {@code allowRemoteAdminPreview=true} and the caller is
     *       a super admin or holds the plugin/theme management role (OR semantics).</li>
     * </ul>
     */
    public Mono<Boolean> isAllowed(ServerWebExchange exchange, WorktreePluginSettings settings) {
        if (exchange == null || settings == null || !settings.getBasic().isEnabled()) {
            return Mono.just(false);
        }
        String host = extractHost(exchange);
        var security = settings.getSecurity();

        boolean loopbackHostMatched = isLoopbackOrLocalhost(host) && security.isAllowLocalhostAnonymous();
        if (loopbackHostMatched) {
            // A forged localhost Host from a public address or via a proxy forwarding public clients
            // must never fall through to other allow rules.
            if (!isTrustedLocalSource(exchange)) {
                return Mono.just(false);
            }
            return isPreviewAllowedUnderThemeRules(exchange);
        }

        if (matchesExtraAllowedHosts(host, security.parsedExtraAllowedHosts())) {
            return isPreviewAllowedUnderThemeRules(exchange);
        }

        if (!security.isAllowRemoteAdminPreview()) {
            return Mono.just(false);
        }
        return isThemePreviewDisabledBySystem()
            .flatMap(disabled -> disabled ? hasThemeManagementRole(exchange) : isAdminOrManager(exchange));
    }

    /**
     * Check that socket remoteAddress and forwarding chain (if present) are all local/private.
     * Public entries or unparseable tokens in forwarding headers cause fail-closed rejection.
     */
    public static boolean isTrustedLocalSource(ServerWebExchange exchange) {
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        if (remote == null || remote.getAddress() == null) {
            // MockServerHttpRequest leaves remoteAddress null unless explicitly set; fail closed.
            return false;
        }
        if (!isLoopbackOrPrivateAddress(remote.getAddress())) {
            return false;
        }
        return areForwardingHeadersPrivate(exchange);
    }

    private static boolean areForwardingHeadersPrivate(ServerWebExchange exchange) {
        List<String> forwardedValues = exchange.getRequest().getHeaders().get("Forwarded");
        if (forwardedValues != null) {
            for (String headerValue : forwardedValues) {
                if (StringUtils.isBlank(headerValue)) {
                    continue;
                }
                var matcher = FOR_PARAM.matcher(headerValue);
                boolean found = false;
                while (matcher.find()) {
                    found = true;
                    if (!isLoopbackOrPrivateLiteral(matcher.group(1))) {
                        return false;
                    }
                }
                // Fail closed if a Forwarded header carries unparseable for= or public/obfuscated hints
                // without verifiable for= IPs (only proto/host-by headers are ignored when unambiguous).
                String lower = headerValue.toLowerCase(Locale.ROOT);
                if (!found && (lower.contains("for") || lower.contains("unknown") || lower.contains("_"))) {
                    return false;
                }
            }
        }

        List<String> xffValues = exchange.getRequest().getHeaders().get("X-Forwarded-For");
        if (xffValues != null) {
            for (String headerValue : xffValues) {
                if (StringUtils.isBlank(headerValue)) {
                    continue;
                }
                for (String token : headerValue.split(",")) {
                    String trimmed = token.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    if (!isLoopbackOrPrivateLiteral(trimmed)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean isLoopbackOrPrivateLiteral(String raw) {
        String s = StringUtils.strip(StringUtils.trimToEmpty(raw), "\"'");
        if (s.isEmpty()) {
            return false;
        }
        // Strip surrounding brackets and optional port for IPv6: [::1]:8080
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            if (end <= 0) {
                return false;
            }
            String tail = s.substring(end + 1);
            if (!tail.isEmpty() && !tail.matches(":\\d+")) {
                return false;
            }
            s = s.substring(1, end);
        } else if (s.indexOf(':') >= 0 && s.indexOf(':') == s.lastIndexOf(':')) {
            // IPv4 with port: 1.2.3.4:8080 (exactly one colon; IPv6 has 2+ colons or bracket form)
            int colon = s.indexOf(':');
            String tail = s.substring(colon + 1);
            if (!tail.matches("\\d+")) {
                return false;
            }
            s = s.substring(0, colon);
        }

        if (s.contains("%")) {
            s = s.substring(0, s.indexOf('%'));
        }
        try {
            if (IPv4_LITERAL.matcher(s).matches()) {
                String[] parts = s.split("\\.");
                int value = 0;
                for (String part : parts) {
                    int n = Integer.parseInt(part);
                    if (n < 0 || n > 255) {
                        return false;
                    }
                    value = (value << 8) | n;
                }
                return isLoopbackOrPrivateAddress(Inet4Address.getByAddress(byteArrayFromInt(value)));
            }
            if (s.contains(":") && IPv6_LITERAL.matcher(s).matches()) {
                // getByName on an IPv6 literal never performs DNS resolution.
                InetAddress addr = InetAddress.getByName(s);
                return isLoopbackOrPrivateAddress(addr);
            }
            // Reject hostnames, unknown, obfuscated nodes, etc. — never trigger DNS lookups.
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] byteArrayFromInt(int value) {
        return new byte[] {
            (byte) ((value >>> 24) & 0xff),
            (byte) ((value >>> 16) & 0xff),
            (byte) ((value >>> 8) & 0xff),
            (byte) (value & 0xff)
        };
    }

    private static boolean isLoopbackOrPrivateAddress(InetAddress addr) {
        if (addr == null) {
            return false;
        }
        if (addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        // IPv6 ULA fc00::/7 (first byte 0xfc or 0xfd)
        return bytes != null && bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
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

    private Mono<Boolean> isPreviewAllowedUnderThemeRules(ServerWebExchange exchange) {
        return isThemePreviewDisabledBySystem()
            .flatMap(disabled -> {
                if (!disabled) {
                    return Mono.just(true);
                }
                // Halo ThemeResolver only lets theme management role holders preview when disabled.
                return hasThemeManagementRole(exchange);
            });
    }

    private Mono<Boolean> isThemePreviewDisabledBySystem() {
        long now = System.currentTimeMillis();
        CachedPreviewRule cached = previewRuleCache.get();
        if (cached != null && now < cached.expiresAtMillis()) {
            return Mono.just(cached.disabled());
        }
        if (client == null) {
            return Mono.just(false);
        }
        return client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG)
            .map(cm -> {
                if (cm.getData() == null) {
                    return false;
                }
                SystemSetting.ThemeRouteRules rules = SystemSetting.get(
                    cm.getData(), SystemSetting.ThemeRouteRules.GROUP, SystemSetting.ThemeRouteRules.class);
                return rules != null && rules.isDisableThemePreview();
            })
            .defaultIfEmpty(false)
            .doOnNext(disabled -> previewRuleCache.set(
                new CachedPreviewRule(disabled, System.currentTimeMillis() + PREVIEW_RULE_CACHE_TTL_MILLIS)))
            .onErrorResume(e -> {
                // Fail closed: if we cannot read the preview-disable setting, do not allow anonymous bypass.
                previewRuleCache.set(new CachedPreviewRule(true, System.currentTimeMillis() + 1_000L));
                return Mono.just(true);
            });
    }

    private Mono<Boolean> hasThemeManagementRole(ServerWebExchange exchange) {
        return currentAuthentication(exchange).flatMap(authOpt -> {
            if (authOpt.isEmpty()) {
                return Mono.just(false);
            }
            Set<String> roleNames = extractRoleNames(authOpt.get());
            if (roleNames.contains(SUPER_ROLE_NAME)) {
                return Mono.just(true);
            }
            if (roleNames.isEmpty()) {
                return Mono.just(false);
            }
            return roleService.contains(roleNames, Set.of(THEME_MANAGE_ROLE_NAME))
                .defaultIfEmpty(false)
                .onErrorReturn(false);
        });
    }

    /**
     * Resolve admin/manager with OR semantics using real Role metadata names (never UI permission strings).
     */
    Mono<Boolean> isAdminOrManager(ServerWebExchange exchange) {
        return currentAuthentication(exchange).flatMap(authOpt -> {
            if (authOpt.isEmpty()) {
                return Mono.just(false);
            }
            Set<String> roleNames = extractRoleNames(authOpt.get());
            if (roleNames.contains(SUPER_ROLE_NAME)) {
                return Mono.just(true);
            }
            if (roleNames.isEmpty()) {
                return Mono.just(false);
            }
            // DefaultRoleService.contains() checks containsAll over Role.metadata.name, so query each
            // candidate role separately and combine with logical OR.
            Mono<Boolean> hasPluginRole = roleService.contains(roleNames, Set.of(PLUGIN_MANAGE_ROLE_NAME))
                .defaultIfEmpty(false)
                .onErrorReturn(false);
            Mono<Boolean> hasThemeRole = roleService.contains(roleNames, Set.of(THEME_MANAGE_ROLE_NAME))
                .defaultIfEmpty(false)
                .onErrorReturn(false);
            return Mono.zip(hasPluginRole, hasThemeRole, (a, b) -> a || b);
        });
    }

    /**
     * Load authentication from ReactiveSecurityContextHolder first (inside Spring Security chain or
     * tests), falling back to ServerSecurityContextRepository (WebSession repository in Halo) when
     * invoked from an AdditionalWebFilter before Spring Security's WebFilterChainProxy (-101 vs -100).
     */
    private Mono<Optional<Authentication>> currentAuthentication(ServerWebExchange exchange) {
        return ReactiveSecurityContextHolder.getContext()
            .mapNotNull(SecurityContext::getAuthentication)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(fromContext -> {
                if (isValidNonAnonymousAuth(fromContext.orElse(null))) {
                    return Mono.just(fromContext);
                }
                if (exchange == null || securityContextRepository == null) {
                    return Mono.just(Optional.empty());
                }
                return securityContextRepository.load(exchange)
                    .mapNotNull(SecurityContext::getAuthentication)
                    .filter(this::isValidNonAnonymousAuth)
                    .map(Optional::of)
                    .defaultIfEmpty(Optional.empty())
                    .onErrorResume(e -> Mono.just(Optional.empty()));
            });
    }

    private boolean isValidNonAnonymousAuth(Authentication auth) {
        return auth != null
            && auth.isAuthenticated()
            && !AnonymousUserConst.isAnonymousUser(auth.getName());
    }

    private Set<String> extractRoleNames(Authentication auth) {
        Collection<? extends GrantedAuthority> authorities = auth.getAuthorities();
        if (authorities == null || authorities.isEmpty()) {
            return Set.of();
        }
        Set<String> roles = new HashSet<>();
        for (GrantedAuthority ga : authorities) {
            if (ga == null || ga.getAuthority() == null) {
                continue;
            }
            String authority = ga.getAuthority();
            if (authority.startsWith(ROLE_PREFIX)) {
                String name = authority.substring(ROLE_PREFIX.length());
                if (StringUtils.isNotBlank(name)) {
                    roles.add(name);
                }
            }
        }
        return roles;
    }
}

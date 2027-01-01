package top.roozen.themeworktree.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * Verifies {@code src/main/resources/extensions/roleTemplate.yaml} against all 11
 * {@link top.roozen.themeworktree.endpoint.WorktreeConsoleEndpoint} endpoints and the generic CR API.
 *
 * <p>Note: Halo's {@code RequestInfoFactory} and {@code RbacRequestEvaluation} live in Halo's
 * {@code application} module and are not present in {@code run.halo.app:api:2.28.0}. The helper
 * methods below reproduce Halo v2.28.0's exact parsing and matching algorithm for deterministic
 * offline verification.
 */
class RoleTemplateRbacTest {

    private record PolicyRule(
        List<String> apiGroups,
        List<String> resources,
        List<String> nonResourceURLs,
        List<String> verbs
    ) {
    }

    private record RequestInfo(
        boolean isResourceRequest,
        String path,
        String verb,
        String apiGroup,
        String resource,
        String subresource,
        String name
    ) {
    }

    private record EndpointCase(String method, String path) {
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadRoleTemplate() throws IOException {
        Path path = Path.of("src/main/resources/extensions/roleTemplate.yaml");
        String content = Files.readString(path, StandardCharsets.UTF_8);
        return new Yaml().load(content);
    }

    @SuppressWarnings("unchecked")
    private List<PolicyRule> extractRules(Map<String, Object> role) {
        List<Map<String, Object>> rawRules = (List<Map<String, Object>>) role.get("rules");
        return rawRules.stream()
            .map(r -> new PolicyRule(
                listOrEmpty(r.get("apiGroups")),
                listOrEmpty(r.get("resources")),
                listOrEmpty(r.get("nonResourceURLs")),
                listOrEmpty(r.get("verbs"))
            ))
            .toList();
    }

    @SuppressWarnings("unchecked")
    private List<String> listOrEmpty(Object value) {
        return value instanceof List<?> list ? (List<String>) list : List.of();
    }

    /**
     * Reproduces Halo v2.28.0 {@code RequestInfoFactory.newRequestInfo} for {@code /apis/{group}/{version}/...}.
     */
    private RequestInfo parseRequestInfo(String method, String rawPath) {
        String verb = switch (method.toUpperCase()) {
            case "POST" -> "create";
            case "GET", "HEAD" -> "get";
            case "PUT" -> "update";
            case "PATCH" -> "patch";
            case "DELETE" -> "delete";
            default -> "";
        };

        String trimmed = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
        String[] segments = trimmed.split("/");
        if (segments.length < 4 || !"apis".equals(segments[0])) {
            return new RequestInfo(false, rawPath, verb, "", "", "", "");
        }
        String apiGroup = segments[1];
        // segments[2] is apiVersion
        int restStart = 3;
        int restLen = segments.length - restStart;
        String resource = segments[restStart];
        String name = restLen >= 2 ? segments[restStart + 1] : "";
        String subresource = restLen >= 3 ? segments[restStart + 2] : "";

        if ("get".equals(verb) && name.isEmpty()) {
            verb = "list";
        }

        // Critical Halo v2.28.0 RequestInfoFactory rule:
        // POST /{resource}/{name} (no subresource) is downgraded to a non-resource request!
        boolean isResourceRequest = !( !name.isEmpty() && subresource.isEmpty() && "create".equals(verb) );
        return new RequestInfo(isResourceRequest, rawPath, verb, apiGroup, resource, subresource, name);
    }

    /**
     * Reproduces Halo v2.28.0 {@code RbacRequestEvaluation.ruleAllows}.
     */
    private boolean ruleAllows(PolicyRule rule, RequestInfo info) {
        if (!verbMatches(rule.verbs(), info.verb())) {
            return false;
        }
        if (info.isResourceRequest()) {
            if (!apiGroupMatches(rule.apiGroups(), info.apiGroup())) {
                return false;
            }
            String combinedResource = info.subresource().isEmpty()
                ? info.resource()
                : info.resource() + "/" + info.subresource();
            return resourceMatches(rule.resources(), combinedResource);
        }
        return nonResourceURLMatches(rule.nonResourceURLs(), info.path());
    }

    private boolean rulesAllow(List<PolicyRule> rules, RequestInfo info) {
        return rules.stream().anyMatch(rule -> ruleAllows(rule, info));
    }

    private boolean verbMatches(List<String> verbs, String requestedVerb) {
        return verbs.contains("*") || verbs.contains(requestedVerb);
    }

    private boolean apiGroupMatches(List<String> groups, String requestedGroup) {
        return groups.contains("*") || groups.contains(requestedGroup);
    }

    private boolean resourceMatches(List<String> resources, String combinedResource) {
        return resources.contains("*") || resources.contains(combinedResource);
    }

    private boolean nonResourceURLMatches(List<String> urls, String path) {
        for (String pattern : urls) {
            if ("*".equals(pattern) || pattern.equals(path)) {
                return true;
            }
            if (pattern.endsWith("*") && path.startsWith(pattern.substring(0, pattern.length() - 1))) {
                return true;
            }
        }
        return false;
    }

    @Test
    @SuppressWarnings("unchecked")
    void roleTemplatePreservesNameAndDropsInvalidEntries() throws IOException {
        Map<String, Object> role = loadRoleTemplate();
        Map<String, Object> metadata = (Map<String, Object>) role.get("metadata");
        assertThat(metadata.get("name")).isEqualTo("role-template-theme-worktree-manage");

        List<PolicyRule> rules = extractRules(role);
        for (PolicyRule rule : rules) {
            assertThat(rule.resources()).doesNotContain("themes", "worktrees/browse");
        }

        // Generic CR rule must be strictly read-only
        PolicyRule crRule = rules.stream()
            .filter(r -> r.apiGroups().contains("worktree.roozen.top"))
            .findFirst()
            .orElseThrow();
        assertThat(crRule.resources()).containsExactly("themeworktrees");
        assertThat(crRule.verbs()).containsExactlyInAnyOrder("get", "list");
    }

    @Test
    void allowsAllElevenConsoleEndpointsAndDeniesUnauthorizedAndGenericCrWrites() throws IOException {
        List<PolicyRule> manageRules = extractRules(loadRoleTemplate());
        List<PolicyRule> unauthorizedRules = List.of();
        String consoleBase = "/apis/console.api.worktree.roozen.top/v1alpha1";

        List<EndpointCase> allEleven = List.of(
            new EndpointCase("GET", consoleBase + "/worktrees"),
            new EndpointCase("GET", consoleBase + "/worktrees/browse"),
            new EndpointCase("POST", consoleBase + "/worktrees/scan"),
            new EndpointCase("POST", consoleBase + "/worktrees"),
            new EndpointCase("PUT", consoleBase + "/worktrees/wt-demo-feat"),
            new EndpointCase("DELETE", consoleBase + "/worktrees/wt-demo-feat"),
            new EndpointCase("POST", consoleBase + "/worktrees/wt-demo-feat/reload"),
            new EndpointCase("POST", consoleBase + "/worktrees/wt-demo-feat/sync-config"),
            new EndpointCase("POST", consoleBase + "/worktrees/cleanup"),
            new EndpointCase("POST", consoleBase + "/worktrees/sync-config-all"),
            new EndpointCase("POST", consoleBase + "/worktrees/reload-all")
        );

        // Confirm the 4 2-segment POST endpoints are indeed treated as non-resource requests
        Set<String> expectedNonResource = Set.of(
            consoleBase + "/worktrees/scan",
            consoleBase + "/worktrees/cleanup",
            consoleBase + "/worktrees/sync-config-all",
            consoleBase + "/worktrees/reload-all"
        );
        for (EndpointCase ep : allEleven) {
            RequestInfo info = parseRequestInfo(ep.method(), ep.path());
            if (expectedNonResource.contains(ep.path())) {
                assertThat(info.isResourceRequest()).as("Expected non-resource for %s %s", ep.method(), ep.path()).isFalse();
                assertThat(info.verb()).isEqualTo("create");
            }
            assertThat(rulesAllow(manageRules, info))
                .as("Manage role must allow %s %s (info=%s)", ep.method(), ep.path(), info)
                .isTrue();
            assertThat(rulesAllow(unauthorizedRules, info))
                .as("Unauthorized role must deny %s %s", ep.method(), ep.path())
                .isFalse();
        }

        // Generic CR API: read allowed, write operations strictly denied
        String crBase = "/apis/worktree.roozen.top/v1alpha1/themeworktrees";
        assertThat(rulesAllow(manageRules, parseRequestInfo("GET", crBase))).isTrue();
        assertThat(rulesAllow(manageRules, parseRequestInfo("GET", crBase + "/wt-demo-feat"))).isTrue();
        for (String method : List.of("POST", "PUT", "PATCH", "DELETE")) {
            String target = "POST".equals(method) ? crBase : crBase + "/wt-demo-feat";
            assertThat(rulesAllow(manageRules, parseRequestInfo(method, target)))
                .as("Generic CR write %s %s must be denied", method, target)
                .isFalse();
        }
    }
}

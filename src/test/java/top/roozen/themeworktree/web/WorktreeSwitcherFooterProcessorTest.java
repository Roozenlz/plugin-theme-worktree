package top.roozen.themeworktree.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.thymeleaf.context.ITemplateContext;
import org.thymeleaf.context.IWebContext;
import org.thymeleaf.model.IModel;
import org.thymeleaf.model.IModelFactory;
import org.thymeleaf.model.IProcessableElementTag;
import org.thymeleaf.model.IText;
import org.thymeleaf.processor.element.IElementTagStructureHandler;
import org.thymeleaf.web.IWebExchange;
import reactor.core.publisher.Mono;
import top.roozen.themeworktree.config.WorktreePluginSettings;
import top.roozen.themeworktree.config.WorktreeSettingsService;
import top.roozen.themeworktree.core.WorktreeHostPolicy;
import top.roozen.themeworktree.core.WorktreeRegistry;
import top.roozen.themeworktree.extension.ThemeWorktree;

class WorktreeSwitcherFooterProcessorTest {

    private ThemeWorktree buildReadyWorktree(String slug, String displayName, Path dir) {
        var wt = new ThemeWorktree();
        var meta = new run.halo.app.extension.Metadata();
        meta.setName("wt-theme-demo-" + slug);
        wt.setMetadata(meta);
        var spec = new ThemeWorktree.Spec();
        spec.setSlug(slug);
        spec.setBaseThemeName("theme-demo");
        spec.setDisplayName(displayName);
        spec.setBranch("feat/" + slug);
        spec.setWorktreePath(dir.toString());
        spec.setEnabled(true);
        spec.setUiPluginOverride(true);
        wt.setSpec(spec);
        var status = new ThemeWorktree.Status();
        status.setShadowThemeName("wt-theme-demo-" + slug);
        status.setPhase(ThemeWorktree.Phase.READY);
        status.setHasTemplates(true);
        status.setHasUiPluginDist(true);
        wt.setStatus(status);
        return wt;
    }

    private interface WebTemplateContext extends ITemplateContext, IWebContext {
    }

    private record Fixture(
        WebTemplateContext context,
        IWebExchange webExchange,
        IModel model,
        AtomicReference<String> capturedHtml
    ) {
    }

    private Fixture createFixture(Boolean allowedAttr, ResolvedWorktreeContext activeCtx, ServerWebExchange exchange) {
        var webExchange = mock(IWebExchange.class);
        when(webExchange.getAttributeValue(ResolvedWorktreeContext.ALLOWED_ATTR)).thenReturn(allowedAttr);
        when(webExchange.getAttributeValue(ResolvedWorktreeContext.EXCHANGE_ATTR)).thenReturn(activeCtx);
        when(webExchange.getAttributeValue(ServerWebExchange.class.getName())).thenReturn(exchange);

        var context = mock(WebTemplateContext.class);
        when(context.getExchange()).thenReturn(webExchange);
        var modelFactory = mock(IModelFactory.class);
        when(context.getModelFactory()).thenReturn(modelFactory);

        var captured = new AtomicReference<String>();
        when(modelFactory.createText(anyString())).thenAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return mock(IText.class);
        });
        var model = mock(IModel.class);
        return new Fixture(context, webExchange, model, captured);
    }

    @Test
    void skipsInjectionWhenNoRoutableWorktrees() {
        var registry = new WorktreeRegistry();
        var settingsService = mock(WorktreeSettingsService.class);
        var hostPolicy = mock(WorktreeHostPolicy.class);
        var processor = new WorktreeSwitcherFooterProcessor(settingsService, hostPolicy, registry);
        var fixture = createFixture(Boolean.TRUE, null, null);

        processor.process(
            fixture.context(),
            mock(IProcessableElementTag.class),
            mock(IElementTagStructureHandler.class),
            fixture.model()
        ).block();

        verifyNoInteractions(settingsService, hostPolicy);
        verify(fixture.model(), never()).add(any());
        assertThat(fixture.capturedHtml().get()).isNull();
    }

    @Test
    void skipsInjectionWhenPluginDisabledOrWidgetDisabled(@TempDir Path tempDir) {
        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(buildReadyWorktree("feat-a", "Feature A", tempDir)));

        var hostPolicy = mock(WorktreeHostPolicy.class);
        var settingsService = mock(WorktreeSettingsService.class);
        var processor = new WorktreeSwitcherFooterProcessor(settingsService, hostPolicy, registry);

        // basic.enabled = false
        var pluginDisabled = WorktreePluginSettings.defaults();
        pluginDisabled.getBasic().setEnabled(false);
        when(settingsService.getSettings()).thenReturn(Mono.just(pluginDisabled));
        var f1 = createFixture(Boolean.TRUE, null, null);
        processor.process(f1.context(), mock(IProcessableElementTag.class), mock(IElementTagStructureHandler.class), f1.model()).block();
        verify(f1.model(), never()).add(any());

        // routing.enableFrontendWidget = false
        var widgetDisabled = WorktreePluginSettings.defaults();
        widgetDisabled.getRouting().setEnableFrontendWidget(false);
        when(settingsService.getSettings()).thenReturn(Mono.just(widgetDisabled));
        var f2 = createFixture(Boolean.TRUE, null, null);
        processor.process(f2.context(), mock(IProcessableElementTag.class), mock(IElementTagStructureHandler.class), f2.model()).block();
        verify(f2.model(), never()).add(any());
        verifyNoInteractions(hostPolicy);
    }

    @Test
    void skipsInjectionWhenAllowedAttrIsFalse(@TempDir Path tempDir) {
        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(buildReadyWorktree("feat-a", "Feature A", tempDir)));

        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(WorktreePluginSettings.defaults()));
        var hostPolicy = mock(WorktreeHostPolicy.class);
        var processor = new WorktreeSwitcherFooterProcessor(settingsService, hostPolicy, registry);

        var fixture = createFixture(Boolean.FALSE, null, null);
        processor.process(
            fixture.context(),
            mock(IProcessableElementTag.class),
            mock(IElementTagStructureHandler.class),
            fixture.model()
        ).block();

        verifyNoInteractions(hostPolicy);
        verify(fixture.model(), never()).add(any());
    }

    @Test
    void fallsBackToHostPolicyWhenAllowedAttrMissing(@TempDir Path tempDir) {
        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(buildReadyWorktree("feat-a", "Feature A", tempDir)));

        var settings = WorktreePluginSettings.defaults();
        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(settings));
        var hostPolicy = mock(WorktreeHostPolicy.class);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("http://localhost:8090/"));
        var processor = new WorktreeSwitcherFooterProcessor(settingsService, hostPolicy, registry);

        when(hostPolicy.isAllowed(exchange, settings)).thenReturn(Mono.just(false));
        var deniedFixture = createFixture(null, null, exchange);
        processor.process(deniedFixture.context(), mock(IProcessableElementTag.class), mock(IElementTagStructureHandler.class), deniedFixture.model()).block();
        verify(deniedFixture.model(), never()).add(any());

        when(hostPolicy.isAllowed(exchange, settings)).thenReturn(Mono.just(true));
        var allowedFixture = createFixture(null, null, exchange);
        processor.process(allowedFixture.context(), mock(IProcessableElementTag.class), mock(IElementTagStructureHandler.class), allowedFixture.model()).block();
        verify(allowedFixture.model()).add(any());
        assertThat(allowedFixture.capturedHtml().get()).contains("halo-theme-worktree-switcher");
    }

    @Test
    void injectsMainAndActiveWorktreeSnippetsWithCloseBadgeAndDismissControls(@TempDir Path tempDir) {
        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(buildReadyWorktree("feat-a", "Feature A", tempDir)));
        var resolvedWt = registry.findRoutableBySlug("feat-a").orElseThrow();

        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(WorktreePluginSettings.defaults()));
        var hostPolicy = mock(WorktreeHostPolicy.class);
        var processor = new WorktreeSwitcherFooterProcessor(settingsService, hostPolicy, registry);

        // 1. Main theme state
        var mainFixture = createFixture(Boolean.TRUE, null, null);
        processor.process(mainFixture.context(), mock(IProcessableElementTag.class), mock(IElementTagStructureHandler.class), mainFixture.model()).block();
        String mainHtml = mainFixture.capturedHtml().get();
        assertThat(mainHtml)
            .isNotNull()
            .contains("<div id=\"halo-theme-worktree-switcher\"></div>")
            .contains("\"currentSlug\":null")
            .contains("\"currentSource\":\"MAIN\"")
            .contains("\"currentDisplayName\":\"Main\"")
            .contains("attachShadow({ mode: 'open' })")
            .contains("prefers-reduced-motion: reduce")
            .contains("calc(100% + 10px)")
            // sessionStorage persistence wrapped in try/catch
            .contains("var CLOSE_KEY = 'halo-theme-worktree-switcher-closed';")
            .contains("sessionStorage.getItem(CLOSE_KEY) === '1'")
            .contains("sessionStorage.setItem(CLOSE_KEY, '1')")
            .contains("sessionStorage.removeItem(CLOSE_KEY)")
            .contains("catch (e)")
            // Non-nested pill buttons and close button semantics
            .contains("var pill = document.createElement('div');")
            .contains("var pillMain = document.createElement('button');")
            .contains("pillMain.setAttribute('aria-expanded', 'false');")
            .contains("var pillClose = createCloseBtn('pill-close');")
            .contains("var hdrClose = createCloseBtn('hdr-close');")
            .contains("btn.setAttribute('aria-label', '关闭悬浮切换栏');")
            .contains("btn.setAttribute('title', '关闭（当前标签页会话内收起为角标）');")
            .contains("pill.appendChild(pillMain);")
            .contains("pill.appendChild(pillClose);")
            // Minimized corner badge and restore flow
            .contains("mini.className = 'mini';")
            .contains("mini.setAttribute('aria-label', '展开 Theme Worktree 切换器');")
            .contains("mini.setAttribute('title', '展开 Theme Worktree 切换器');")
            .contains("applyCollapsed(readClosed(), false);")
            .contains("writeClosed(false);")
            .contains("applyCollapsed(false, true);")
            // Escape and outside-click handlers
            .contains("e.key === 'Escape' && panel.classList.contains('open')")
            .contains("e.composedPath")
            .contains("path.indexOf(host) === -1");

        // 2. Active worktree state
        var activeCtx = new ResolvedWorktreeContext(resolvedWt, ResolvedWorktreeContext.MatchSource.SUBDOMAIN);
        var wtFixture = createFixture(Boolean.TRUE, activeCtx, null);
        processor.process(wtFixture.context(), mock(IProcessableElementTag.class), mock(IElementTagStructureHandler.class), wtFixture.model()).block();
        String wtHtml = wtFixture.capturedHtml().get();
        assertThat(wtHtml)
            .isNotNull()
            .contains("\"currentSlug\":\"feat-a\"")
            .contains("\"currentSource\":\"SUBDOMAIN\"")
            .contains("\"currentDisplayName\":\"Feature A\"")
            .contains("\"hasUi\":true");
    }

    @Test
    void escapesScriptClosingSequenceInPayloadJson(@TempDir Path tempDir) {
        var registry = new WorktreeRegistry();
        String xss = "Evil</script><script>alert(1)</script>";
        registry.replaceAll(List.of(buildReadyWorktree("xss-wt", xss, tempDir)));
        var resolvedWt = registry.findRoutableBySlug("xss-wt").orElseThrow();

        var settingsService = mock(WorktreeSettingsService.class);
        when(settingsService.getSettings()).thenReturn(Mono.just(WorktreePluginSettings.defaults()));
        var processor = new WorktreeSwitcherFooterProcessor(settingsService, mock(WorktreeHostPolicy.class), registry);

        var activeCtx = new ResolvedWorktreeContext(resolvedWt, ResolvedWorktreeContext.MatchSource.COOKIE);
        var fixture = createFixture(Boolean.TRUE, activeCtx, null);
        processor.process(fixture.context(), mock(IProcessableElementTag.class), mock(IElementTagStructureHandler.class), fixture.model()).block();

        String html = fixture.capturedHtml().get();
        assertThat(html)
            .isNotNull()
            .contains("<\\/script>")
            .doesNotContain("Evil</script>");
        // Inside HTML raw-text <script>, only an unescaped </script can break out;
        // verify the closing tag appears strictly once (at the end of the snippet).
        assertThat(countOccurrences(html, "</script>")).isEqualTo(1);
        assertThat(html.trim()).endsWith("</script>");
        assertThat(countOccurrences(html.toLowerCase(), "</script")).isEqualTo(1);
    }

    private int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}

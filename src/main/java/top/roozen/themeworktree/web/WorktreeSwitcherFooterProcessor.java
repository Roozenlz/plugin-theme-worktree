package top.roozen.themeworktree.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.thymeleaf.context.ITemplateContext;
import org.thymeleaf.context.IWebContext;
import org.thymeleaf.model.IModel;
import org.thymeleaf.model.IProcessableElementTag;
import org.thymeleaf.processor.element.IElementTagStructureHandler;
import reactor.core.publisher.Mono;
import run.halo.app.theme.dialect.TemplateFooterProcessor;
import top.roozen.themeworktree.config.WorktreeSettingsService;
import top.roozen.themeworktree.core.WorktreeHostPolicy;
import top.roozen.themeworktree.core.WorktreeRegistry;

@Slf4j
@Component
@RequiredArgsConstructor
public class WorktreeSwitcherFooterProcessor implements TemplateFooterProcessor {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final WorktreeSettingsService settingsService;
    private final WorktreeHostPolicy hostPolicy;
    private final WorktreeRegistry registry;

    @Override
    public Mono<Void> process(
        ITemplateContext context,
        IProcessableElementTag tag,
        IElementTagStructureHandler structureHandler,
        IModel model
    ) {
        List<WorktreeRegistry.ResolvedWorktree> worktrees = registry.listRoutable();
        if (worktrees.isEmpty()) {
            return Mono.empty();
        }
        return settingsService.getSettings()
            .flatMap(settings -> {
                if (!settings.getBasic().isEnabled() || !settings.getRouting().isFrontendWidgetEnabled()) {
                    return Mono.empty();
                }
                ResolvedWorktreeContext activeCtx = readAttribute(
                    context, ResolvedWorktreeContext.EXCHANGE_ATTR, ResolvedWorktreeContext.class);
                Boolean preAllowed = readAttribute(
                    context, ResolvedWorktreeContext.ALLOWED_ATTR, Boolean.class);
                Mono<Boolean> allowMono;
                if (preAllowed != null) {
                    allowMono = Mono.just(preAllowed);
                } else {
                    ServerWebExchange exchange = extractExchange(context);
                    allowMono = exchange != null
                        ? hostPolicy.isAllowed(exchange, settings)
                        : Mono.just(settings.getSecurity().isAllowLocalhostAnonymous());
                }

                return allowMono.doOnNext(allowed -> {
                    if (!Boolean.TRUE.equals(allowed)) {
                        return;
                    }
                    String html = buildSwitcherSnippet(activeCtx, worktrees);
                    model.add(context.getModelFactory().createText(html));
                });
            })
            .then();
    }

    private <T> T readAttribute(ITemplateContext context, String attrName, Class<T> type) {
        if (context instanceof IWebContext webContext && webContext.getExchange() != null) {
            Object val = webContext.getExchange().getAttributeValue(attrName);
            if (type.isInstance(val)) {
                return type.cast(val);
            }
        }
        ServerWebExchange exchange = extractExchange(context);
        if (exchange != null) {
            Object val = exchange.getAttribute(attrName);
            if (type.isInstance(val)) {
                return type.cast(val);
            }
        }
        return null;
    }

    private ServerWebExchange extractExchange(ITemplateContext context) {
        if (context instanceof IWebContext webContext && webContext.getExchange() != null) {
            Object attr = webContext.getExchange().getAttributeValue(ServerWebExchange.class.getName());
            if (attr instanceof ServerWebExchange swe) {
                return swe;
            }
        }
        Object attr = context.getVariable("exchange");
        return attr instanceof ServerWebExchange swe ? swe : null;
    }

    private String buildSwitcherSnippet(
        ResolvedWorktreeContext activeCtx,
        List<WorktreeRegistry.ResolvedWorktree> worktrees
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (activeCtx != null) {
            payload.put("currentSlug", activeCtx.worktree().slug());
            payload.put("currentSource", activeCtx.source().name());
            payload.put("currentDisplayName", activeCtx.worktree().displayName());
        } else {
            payload.put("currentSlug", null);
            payload.put("currentSource", "MAIN");
            payload.put("currentDisplayName", "Main");
        }
        List<Map<String, Object>> items = worktrees.stream()
            .map(wt -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("slug", wt.slug());
                m.put("displayName", wt.displayName());
                m.put("branch", wt.branch());
                m.put("baseTheme", wt.baseThemeName());
                m.put("hasUi", wt.hasUiPluginDist());
                return m;
            })
            .toList();
        payload.put("worktrees", items);

        String json;
        try {
            json = MAPPER.writeValueAsString(payload)
                .replace("</", "<\\/");
        } catch (Exception e) {
            return "";
        }

        return """
            <div id="halo-theme-worktree-switcher"></div>
            <script>
            (function(){
              var host = document.getElementById('halo-theme-worktree-switcher');
              if (!host || host.shadowRoot) return;
              var data = __WORKTREE_DATA__;
              var root = host.attachShadow({ mode: 'open' });
              var port = location.port ? (':' + location.port) : '';
              var style = document.createElement('style');
              style.textContent = `
                :host { position: fixed; right: 16px; bottom: 16px; z-index: 2147483000; font-family: system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; font-size: 12px; color-scheme: light dark; }
                .pill { display: inline-flex; align-items: center; gap: 7px; padding: 7px 12px; border-radius: 999px; border: 1px solid rgba(148,163,184,.42); background: rgba(15,23,42,.88); color: #f8fafc; backdrop-filter: blur(10px); cursor: pointer; box-shadow: 0 10px 26px rgba(15,23,42,.26); user-select: none; font: inherit; transition: background-color .16s ease, border-color .16s ease; }
                .pill:hover { background: rgba(15,23,42,.96); border-color: rgba(56,189,248,.6); }
                .pill:focus-visible { outline: 2px solid #38bdf8; outline-offset: 2px; }
                .pill svg { width: 14px; height: 14px; flex-shrink: 0; color: #38bdf8; }
                .dot { width: 7px; height: 7px; border-radius: 50%; background: #34d399; flex-shrink: 0; }
                .dot.wt { background: #38bdf8; }
                .badge { font-size: 10px; font-weight: 600; padding: 1px 6px; border-radius: 999px; background: rgba(255,255,255,.14); color: #cbd5e1; letter-spacing: .02em; }
                .panel { position: absolute; right: 0; bottom: calc(100% + 10px); width: 304px; max-height: 380px; overflow: auto; background: rgba(15,23,42,.95); color: #f1f5f9; border: 1px solid rgba(148,163,184,.32); border-radius: 14px; padding: 10px; box-shadow: 0 18px 42px rgba(2,6,23,.4); backdrop-filter: blur(12px); display: none; box-sizing: border-box; }
                .panel.open { display: block; }
                .hdr { display: flex; justify-content: space-between; align-items: center; padding: 2px 4px 8px; border-bottom: 1px solid rgba(148,163,184,.2); margin-bottom: 8px; }
                .hdr strong { font-size: 12px; font-weight: 600; display: inline-flex; align-items: center; gap: 6px; }
                .hdr strong svg { width: 14px; height: 14px; color: #38bdf8; }
                .hdr a { color: #7dd3fc; text-decoration: none; font-size: 11px; cursor: pointer; }
                .hdr a:hover { text-decoration: underline; }
                .item { padding: 8px 9px; border-radius: 10px; margin-bottom: 6px; background: rgba(255,255,255,.04); border: 1px solid rgba(148,163,184,.16); transition: background-color .16s ease, border-color .16s ease; }
                .item.active { background: rgba(56,189,248,.14); border-color: rgba(56,189,248,.45); }
                .item-top { display: flex; justify-content: space-between; align-items: center; gap: 6px; font-weight: 600; font-size: 12px; }
                .item-meta { font-size: 10.5px; color: #94a3b8; margin-top: 2px; font-variant-numeric: tabular-nums; }
                .actions { display: flex; gap: 5px; margin-top: 7px; }
                .btn { flex: 1; text-align: center; padding: 4px 6px; border-radius: 7px; border: 1px solid rgba(148,163,184,.28); background: rgba(255,255,255,.07); color: #e2e8f0; text-decoration: none; cursor: pointer; font: inherit; font-size: 11px; transition: background-color .15s ease, border-color .15s ease; }
                .btn:hover { background: rgba(56,189,248,.22); border-color: rgba(56,189,248,.5); }
                .btn-icon { flex: 0 0 auto; padding: 4px 8px; }
                .foot { display: flex; gap: 6px; margin-top: 8px; padding-top: 8px; border-top: 1px solid rgba(148,163,184,.2); }
                @media (prefers-reduced-motion: reduce) { .pill, .item, .btn { transition: none; } }
              `;
              root.appendChild(style);
              var branchSvg = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="7" cy="18" r="2"/><circle cx="7" cy="6" r="2"/><circle cx="17" cy="12" r="2"/><path d="M7 8v8"/><path d="M7 18c4 0 5-6 8-6"/></svg>';
              var panel = document.createElement('div');
              panel.className = 'panel';
              var hdr = document.createElement('div');
              hdr.className = 'hdr';
              var title = document.createElement('strong');
              title.innerHTML = branchSvg + '<span>Theme Worktrees</span>';
              var mgr = document.createElement('a');
              mgr.href = '/console/theme-worktree';
              mgr.textContent = '控制台';
              hdr.appendChild(title);
              hdr.appendChild(mgr);
              panel.appendChild(hdr);
              data.worktrees.forEach(function(wt){
                var row = document.createElement('div');
                row.className = 'item' + (data.currentSlug === wt.slug ? ' active' : '');
                var top = document.createElement('div');
                top.className = 'item-top';
                top.textContent = wt.displayName || wt.slug;
                var meta = document.createElement('div');
                meta.className = 'item-meta';
                meta.textContent = wt.slug + ' · ' + wt.baseTheme + (wt.hasUi ? ' · ui-plugin' : '');
                var acts = document.createElement('div');
                acts.className = 'actions';
                var switchBtn = document.createElement('a');
                switchBtn.className = 'btn';
                switchBtn.href = location.pathname + '?__wt=' + encodeURIComponent(wt.slug);
                switchBtn.textContent = 'Cookie 切换';
                var subBtn = document.createElement('a');
                subBtn.className = 'btn';
                subBtn.target = '_blank';
                subBtn.rel = 'noopener';
                subBtn.href = location.protocol + '//' + wt.slug + '.localhost' + port + location.pathname;
                subBtn.textContent = '子域名打开';
                var copyBtn = document.createElement('button');
                copyBtn.type = 'button';
                copyBtn.className = 'btn btn-icon';
                copyBtn.title = '复制 X-Halo-Worktree 请求头';
                copyBtn.textContent = '复制头';
                copyBtn.addEventListener('click', function(){
                  var headerVal = 'X-Halo-Worktree: ' + wt.slug;
                  if (navigator.clipboard && navigator.clipboard.writeText) {
                    navigator.clipboard.writeText(headerVal).then(function(){
                      copyBtn.textContent = '已复制';
                      setTimeout(function(){ copyBtn.textContent = '复制头'; }, 1200);
                    }).catch(function(){});
                  }
                });
                acts.appendChild(subBtn);
                acts.appendChild(switchBtn);
                acts.appendChild(copyBtn);
                row.appendChild(top);
                row.appendChild(meta);
                row.appendChild(acts);
                panel.appendChild(row);
              });
              var foot = document.createElement('div');
              foot.className = 'foot';
              var clearBtn = document.createElement('a');
              clearBtn.className = 'btn';
              clearBtn.href = location.protocol + '//localhost' + port + location.pathname + '?__wt=__clear__';
              clearBtn.textContent = '返回主主题';
              foot.appendChild(clearBtn);
              panel.appendChild(foot);
              var pill = document.createElement('button');
              pill.type = 'button';
              pill.className = 'pill';
              pill.setAttribute('aria-expanded', 'false');
              var dot = document.createElement('span');
              dot.className = 'dot' + (data.currentSlug ? ' wt' : '');
              var iconWrap = document.createElement('span');
              iconWrap.style.display = 'inline-flex';
              iconWrap.innerHTML = branchSvg;
              var label = document.createElement('span');
              label.textContent = data.currentSlug ? ('WT: ' + data.currentSlug) : 'Theme: Main';
              var badge = document.createElement('span');
              badge.className = 'badge';
              badge.textContent = data.currentSource;
              pill.appendChild(dot);
              pill.appendChild(iconWrap);
              pill.appendChild(label);
              pill.appendChild(badge);
              pill.addEventListener('click', function(){
                var open = panel.classList.toggle('open');
                pill.setAttribute('aria-expanded', String(open));
              });
              root.appendChild(panel);
              root.appendChild(pill);
            })();
            </script>
            """.replace("__WORKTREE_DATA__", json);
    }
}

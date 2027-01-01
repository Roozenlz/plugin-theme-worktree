package top.roozen.themeworktree.core;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class ThemeContextBridge {

    public static final String THEME_CONTEXT_CLASS_NAME = "run.halo.app.theme.ThemeContext";

    private final Method builderFactory;
    private final Method nameMethod;
    private final Method pathMethod;
    private final Method activeMethod;
    private final Method versionMethod;
    private final Method buildMethod;
    private final boolean available;
    private final AtomicBoolean warnedRuntimeFailure = new AtomicBoolean(false);

    public ThemeContextBridge() {
        Method bf = null;
        Method nm = null;
        Method pm = null;
        Method am = null;
        Method vm = null;
        Method bm = null;
        boolean ok = false;
        try {
            ClassLoader loader = ThemeContextBridge.class.getClassLoader();
            Class<?> tcClass = Class.forName(THEME_CONTEXT_CLASS_NAME, true, loader);
            bf = tcClass.getMethod("builder");
            Object sampleBuilder = bf.invoke(null);
            Class<?> builderClass = sampleBuilder.getClass();
            nm = builderClass.getMethod("name", String.class);
            pm = builderClass.getMethod("path", Path.class);
            am = builderClass.getMethod("active", boolean.class);
            vm = builderClass.getMethod("version", String.class);
            bm = builderClass.getMethod("build");
            ok = true;
            log.info("ThemeContextBridge initialized: clean URL reflection is available.");
        } catch (Throwable t) {
            log.info("ThemeContextBridge unavailable ({}), will fall back to ?preview-theme forwarding.",
                t.getClass().getSimpleName());
        }
        this.builderFactory = bf;
        this.nameMethod = nm;
        this.pathMethod = pm;
        this.activeMethod = am;
        this.versionMethod = vm;
        this.buildMethod = bm;
        this.available = ok;
    }

    public boolean isAvailable() {
        return available;
    }

    public Optional<Object> buildActiveContext(String shadowThemeName, Path overlayThemePath, String version) {
        if (!available) {
            return Optional.empty();
        }
        try {
            Object builder = builderFactory.invoke(null);
            nameMethod.invoke(builder, shadowThemeName);
            pathMethod.invoke(builder, overlayThemePath);
            activeMethod.invoke(builder, true);
            versionMethod.invoke(builder, version != null ? version : "");
            return Optional.ofNullable(buildMethod.invoke(builder));
        } catch (Throwable t) {
            if (warnedRuntimeFailure.compareAndSet(false, true)) {
                log.warn("ThemeContextBridge invocation failed, degrading to ?preview-theme fallback: {}",
                    t.getMessage());
            }
            return Optional.empty();
        }
    }
}

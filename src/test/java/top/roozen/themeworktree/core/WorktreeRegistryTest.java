package top.roozen.themeworktree.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Metadata;
import top.roozen.themeworktree.extension.ThemeWorktree;

class WorktreeRegistryTest {

    private ThemeWorktree wt(String name, String slug, String baseTheme, String shadowName, boolean enabled) {
        var wt = new ThemeWorktree();
        var meta = new Metadata();
        meta.setName(name);
        wt.setMetadata(meta);
        var spec = new ThemeWorktree.Spec();
        spec.setSlug(slug);
        spec.setBaseThemeName(baseTheme);
        spec.setWorktreePath("/worktrees/" + slug);
        spec.setEnabled(enabled);
        wt.setSpec(spec);
        var status = new ThemeWorktree.Status();
        status.setShadowThemeName(shadowName);
        status.setPhase(enabled ? ThemeWorktree.Phase.READY : ThemeWorktree.Phase.PENDING);
        wt.setStatus(status);
        return wt;
    }

    @Test
    void supportsUpsertRemoveClearAndSortedRoutableList() {
        var registry = new WorktreeRegistry();
        registry.replaceAll(List.of(
            wt("wt-demo-beta", "beta", "theme-demo", "wt-demo-beta", true),
            wt("wt-demo-alpha", "alpha", "theme-demo", "wt-demo-alpha", true),
            wt("wt-demo-paused", "paused", "theme-demo", null, false)
        ));

        assertThat(registry.hasAnyRegistered()).isTrue();
        assertThat(registry.listRoutable()).extracting(WorktreeRegistry.ResolvedWorktree::slug)
            .containsExactly("alpha", "beta");
        assertThat(registry.findBySlug("ALPHA")).isPresent();
        assertThat(registry.findByShadowThemeName("wt-demo-beta")).isPresent();
        assertThat(registry.listByBaseTheme("theme-demo")).hasSize(3);

        registry.upsert(wt("wt-demo-gamma", "gamma", "theme-demo", "wt-demo-gamma", true));
        assertThat(registry.listRoutable()).extracting(WorktreeRegistry.ResolvedWorktree::slug)
            .containsExactly("alpha", "beta", "gamma");

        registry.removeByName("wt-demo-beta");
        assertThat(registry.findBySlug("beta")).isEmpty();
        assertThat(registry.findByShadowThemeName("wt-demo-beta")).isEmpty();

        registry.clear();
        assertThat(registry.hasAnyRegistered()).isFalse();
        assertThat(registry.listRoutable()).isEmpty();
    }

    @Test
    void concurrentReplaceAllAndReadsNeverObserveEmptyWindowOrCrossIndexTear() throws Exception {
        var registry = new WorktreeRegistry();
        var setA = List.of(
            wt("wt-a1", "slug-a1", "theme-demo", "wt-a1", true),
            wt("wt-a2", "slug-a2", "theme-demo", "wt-a2", true)
        );
        var setB = List.of(
            wt("wt-b1", "slug-b1", "theme-demo", "wt-b1", true),
            wt("wt-b2", "slug-b2", "theme-demo", "wt-b2", true)
        );
        registry.replaceAll(setA);

        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(4);

        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Future<?>> futures = new ArrayList<>();
            // Writer thread alternating atomically between setA and setB
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    for (int i = 0; i < 10_000 && !stop.get(); i++) {
                        registry.replaceAll((i & 1) == 0 ? setA : setB);
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    stop.set(true);
                }
            }));

            // 3 reader threads asserting no empty snapshots and consistent cross-index lookup
            for (int r = 0; r < 3; r++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        while (!stop.get()) {
                            List<WorktreeRegistry.ResolvedWorktree> routable = registry.listRoutable();
                            List<String> slugs = routable.stream()
                                .map(WorktreeRegistry.ResolvedWorktree::slug)
                                .toList();
                            if (!slugs.equals(List.of("slug-a1", "slug-a2"))
                                && !slugs.equals(List.of("slug-b1", "slug-b2"))) {
                                throw new AssertionError("Observed partial/mixed snapshot: " + slugs);
                            }
                            if (!registry.hasAnyRegistered()) {
                                throw new AssertionError("Observed empty registry during replaceAll");
                            }
                            registry.findBySlug("slug-a1").ifPresent(found -> {
                                if (!"wt-a1".equals(found.shadowThemeName())) {
                                    throw new AssertionError("Mismatched shadow for slug-a1: " + found.shadowThemeName());
                                }
                            });
                            registry.findByShadowThemeName("wt-b1").ifPresent(found -> {
                                if (!"slug-b1".equals(found.slug())) {
                                    throw new AssertionError("Mismatched slug for wt-b1: " + found.slug());
                                }
                            });
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                        stop.set(true);
                    }
                }));
            }

            assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        }

        assertThat(failure.get()).isNull();
    }
}

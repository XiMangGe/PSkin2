/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  org.bukkit.plugin.java.JavaPlugin
 */
package com.pskin;

import com.pskin.LittleSkinProvider;
import com.pskin.MineskinEndpointManager;
import com.pskin.MineskinResigner;
import com.pskin.MojangSkinProvider;
import com.pskin.PSkinConfig;
import com.pskin.SkinData;
import com.pskin.SkinFetchResult;
import com.pskin.SkinProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import org.bukkit.plugin.java.JavaPlugin;

public class SkinProviderManager {
    // CopyOnWriteArrayList：/pskin reload 会 clear + 重建，而解析线程同时在遍历，
    // 普通 ArrayList 会抛 ConcurrentModificationException 把玩家解析误判成网络错误
    private final List<SkinProvider> providers = new CopyOnWriteArrayList<SkinProvider>();
    private final PSkinConfig config;
    private final JavaPlugin plugin;
    private final MineskinResigner mineskinResigner;
    // 专用解析线程池：resolveSkin 的外层任务会阻塞等待 fetchSkin 完成，
    // 不能放在 ForkJoinPool.commonPool 上，否则并发解析时外层任务占满
    // commonPool 线程、内层任务永远排队，导致线程饥饿死锁
    private final ExecutorService resolveExecutor;

    public SkinProviderManager(JavaPlugin plugin, PSkinConfig config) {
        this(plugin, config, new MineskinEndpointManager(config));
    }

    public SkinProviderManager(JavaPlugin plugin, PSkinConfig config, MineskinEndpointManager endpointManager) {
        this.plugin = plugin;
        this.config = config;
        this.mineskinResigner = new MineskinResigner(plugin.getLogger(), config, endpointManager);
        this.resolveExecutor = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "PSkin2-Resolve");
            t.setDaemon(true);
            return t;
        });
    }

    public void shutdown() {
        this.resolveExecutor.shutdownNow();
    }

    public void init() {
        this.providers.clear();
        List<String> order = this.config.getProviderOrder();
        block8: for (String name : order) {
            String lower = name.toLowerCase();
            switch (lower) {
                case "mojang": {
                    if (!this.config.isMojangEnabled()) continue block8;
                    this.providers.add(new MojangSkinProvider(this.config));
                    this.plugin.getLogger().info("\u5df2\u6ce8\u518c\u76ae\u80a4\u6e90: Mojang (\u6b63\u7248)");
                    continue block8;
                }
                case "littleskin": {
                    if (!this.config.isLittleSkinEnabled()) continue block8;
                    this.providers.add(new LittleSkinProvider(this.config));
                    this.plugin.getLogger().info("\u5df2\u6ce8\u518c\u76ae\u80a4\u6e90: LittleSkin (" + this.config.getLittleSkinApiRoot() + ")");
                    continue block8;
                }
            }
            // 自定义 Yggdrasil 皮肤站（Blessing Skin 兼容）
            if (this.config.isCustomYggdrasil(name)) {
                if (!this.config.isCustomYggdrasilEnabled(name)) continue block8;
                String apiRoot = this.config.getCustomYggdrasilApiRoot(name);
                if (apiRoot == null || apiRoot.isEmpty()) {
                    this.plugin.getLogger().warning("皮肤源 " + name + " 未配置 api-root，已跳过");
                    continue block8;
                }
                this.providers.add(new LittleSkinProvider(this.config, apiRoot, name, this.config.getCustomYggdrasilTimeout(name)));
                this.plugin.getLogger().info("已注册自定义皮肤源: " + name + " (" + apiRoot + ")");
                continue block8;
            }
            this.plugin.getLogger().warning("配置中未知的皮肤源: " + name + "（可用: mojang, littleskin，或在 providers 下配置 type: yggdrasil 的自定义皮肤源）");
        }
        if (this.providers.isEmpty()) {
            this.plugin.getLogger().warning("\u6ca1\u6709\u542f\u7528\u4efb\u4f55\u76ae\u80a4\u6e90\uff01\u8bf7\u5728 config.yml \u7684 providers.order \u4e2d\u914d\u7f6e");
        }
    }

    public CompletableFuture<SkinFetchResult> resolveSkin(String username) {
        return this.resolveSkin(username, null);
    }

    public CompletableFuture<SkinFetchResult> resolveSkin(String username, String forcedSource) {
        return CompletableFuture.supplyAsync(() -> {
            ArrayList<SkinProvider> toTry = new ArrayList<SkinProvider>();
            if (forcedSource != null) {
                for (SkinProvider p : this.providers) {
                    if (!p.getName().equalsIgnoreCase(forcedSource)) continue;
                    toTry.add(p);
                    break;
                }
                if (toTry.isEmpty() && this.config.isDebug()) {
                    this.plugin.getLogger().warning("\u6765\u6e90\u9501\u5b9a\u4e3a " + forcedSource + "\uff0c\u4f46\u8be5\u76ae\u80a4\u6e90\u672a\u542f\u7528");
                }
            } else {
                toTry.addAll(this.providers);
            }
            SkinFetchResult lastError = SkinFetchResult.notFound();
            for (SkinProvider provider : toTry) {
                try {
                    SkinFetchResult result = provider.fetchSkin(username).join();
                    if (result != null && result.isSuccess()) {
                        if (this.config.isDebug()) {
                            this.plugin.getLogger().info("\u901a\u8fc7 " + provider.getName() + " \u89e3\u6790\u5230 " + username + " \u7684\u76ae\u80a4\uff08\u539f\u59cb\u6765\u6e90: " + result.getSkinData().getDisplaySource() + "\uff09");
                        }
                        if (this.config.isMineskinResignEnabled() && !"mojang".equalsIgnoreCase(result.getSkinData().getSource())) {
                            try {
                                SkinData resigned = this.mineskinResigner.resign(result.getSkinData());
                                if (resigned != null && resigned.hasSignature()) {
                                    if (this.config.isDebug()) {
                                        this.plugin.getLogger().info("Mineskin \u91cd\u7b7e\u6210\u529f\uff08\u539f\u59cb\u6765\u6e90: " + resigned.getDisplaySource() + "\uff09");
                                    }
                                    return SkinFetchResult.success(resigned);
                                }
                            }
                            catch (Exception e) {
                                this.plugin.getLogger().warning("Mineskin \u91cd\u7b7e\u5931\u8d25\uff0c\u4f7f\u7528\u539f\u59cb\u76ae\u80a4: " + e.getMessage());
                            }
                        }
                        return result;
                    }
                    if (result == null) continue;
                    lastError = result;
                    if (!this.config.isDebug() || result.getStatus() == SkinFetchResult.Status.NOT_FOUND) continue;
                    this.plugin.getLogger().warning("\u76ae\u80a4\u6e90 " + provider.getName() + " \u83b7\u53d6 " + username + " \u5931\u8d25: " + String.valueOf((Object)result.getStatus()));
                }
                catch (Exception e) {
                    if (this.config.isDebug()) {
                        this.plugin.getLogger().warning("\u76ae\u80a4\u6e90 " + provider.getName() + " \u5904\u7406 " + username + " \u5f02\u5e38: " + e.getMessage());
                    }
                    lastError = SkinFetchResult.networkError();
                }
            }
            if (lastError.getStatus() == SkinFetchResult.Status.NOT_FOUND) {
                return SkinFetchResult.notFound();
            }
            return lastError;
        }, this.resolveExecutor);
    }

    public String getProviderNames() {
        return this.providers.stream().map(SkinProvider::getName).collect(Collectors.joining(", "));
    }

    public boolean isEmpty() {
        return this.providers.isEmpty();
    }
}

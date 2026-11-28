# LSPosed loads this class by name from META-INF/xposed/java_init.list and invokes
# its API 102 lifecycle callbacks from outside the module's DEX.
-keep,allowoptimization public class io.github.aetherpx.hyperostorch.hook.TorchModule {
    public <init>();
    public void onPackageReady(io.github.libxposed.api.XposedModuleInterface$PackageReadyParam);
    public boolean onHotReloading(io.github.libxposed.api.XposedModuleInterface$HotReloadingParam);
    public void onHotReloaded(io.github.libxposed.api.XposedModuleInterface$HotReloadedParam);
}

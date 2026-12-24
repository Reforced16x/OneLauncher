package oneclient.diag.mixin;

import java.util.List;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.MappingResolver;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

public class BenchMixinPlugin implements IMixinConfigPlugin {
    private boolean modeResolved;
    private boolean isOrnithe189;
    private boolean isIntermediary;
    private boolean isUnobfuscated;
    private MappingResolver resolver;

    @Override
    public void onLoad(String mixinPackage) {
        ensureModeResolved();
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    private synchronized void ensureModeResolved() {
        if (modeResolved) {
            return;
        }
        modeResolved = true;

        ClassLoader cl = BenchMixinPlugin.class.getClassLoader();
        String mcVer = "unknown";
        try {
            FabricLoader fl = FabricLoader.getInstance();
            resolver = fl.getMappingResolver();
            mcVer =
                    fl.getModContainer("minecraft")
                            .map(c -> c.getMetadata().getVersion().getFriendlyString())
                            .orElse("unknown");
        } catch (Throwable ignored) {
            resolver = null;
        }

        isOrnithe189 =
                isMappedInOfficial(resolver, "net.minecraft.unmapped.C_76792751")
                        || (cl != null
                                && cl.getResource("net/minecraft/unmapped/C_76792751.class")
                                        != null);
        isIntermediary =
                !isOrnithe189
                        && (isMappedInOfficial(resolver, "net.minecraft.class_310")
                                || (cl != null
                                        && cl.getResource("net/minecraft/class_310.class")
                                                != null));
        isUnobfuscated =
                !isOrnithe189
                        && !isIntermediary
                        && cl != null
                        && cl.getResource("net/minecraft/client/Minecraft.class") != null;

        String mode =
                isOrnithe189
                        ? "ORNITHE_189"
                        : (isIntermediary
                                ? "INTERMEDIARY"
                                : (isUnobfuscated ? "UNOBFUSCATED" : "NONE"));
        System.out.println("[OneClient-Diag] Mixin plugin mode=" + mode + " mc=" + mcVer);
    }

    private static boolean isMappedInOfficial(MappingResolver resolver, String runtimeClass) {
        if (resolver == null) {
            return false;
        }
        try {
            if (!resolver.getNamespaces().contains("official")) {
                return false;
            }
            String unmapped = resolver.unmapClassName("official", runtimeClass);
            return unmapped != null && !unmapped.equals(runtimeClass);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        ensureModeResolved();
        if (mixinClassName.endsWith("Ornithe189BenchMixin")
                || mixinClassName.endsWith("Ornithe189Accessor")
                || mixinClassName.endsWith("Ornithe189Invoker")) {
            return isOrnithe189;
        }
        if (mixinClassName.endsWith("MinecraftBenchMixin")) {
            return isUnobfuscated;
        }
        if (mixinClassName.endsWith("MinecraftIntermediaryBenchMixin")) {
            return isIntermediary;
        }
        ClassLoader cl = BenchMixinPlugin.class.getClassLoader();
        String resource = targetClassName.replace('.', '/') + ".class";
        if (mixinClassName.endsWith("IntermediaryMixin")) {
            return isIntermediary
                    && (isMappedInOfficial(resolver, targetClassName)
                            || (cl != null && cl.getResource(resource) != null));
        }
        return isUnobfuscated && cl != null && cl.getResource(resource) != null;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(
            String targetClassName,
            ClassNode targetClass,
            String mixinClassName,
            IMixinInfo mixinInfo) {}

    @Override
    public void postApply(
            String targetClassName,
            ClassNode targetClass,
            String mixinClassName,
            IMixinInfo mixinInfo) {}
}

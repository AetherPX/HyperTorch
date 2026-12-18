package io.github.aetherpx.hypertorch.hook;

/**
 * Best-effort constant argument checks at call sites.
 *
 * <p>The previous dexlib2 implementation propagated constants through registers and the control-flow
 * graph. DexKit 2.3.1 exposes invoked method descriptors and the const-string literals used by a
 * method, but not registers, instruction offsets, or CFG data. This replacement therefore checks
 * that the callee is invoked and that every non-null String argument appears among the method's
 * const-string literals. It is deliberately an over-approximation: non-string literals (and null
 * wildcard slots) cannot be verified and are ignored, and a string may originate from a different
 * call site in the same method.
 */
final class DexArguments {
    private DexArguments() {}

    static boolean callsWith(TorchDex.MethodInfo method, String callee, Object... arguments) {
        if (!method.invokes(callee)) return false;
        for (Object argument : arguments) {
            if (argument instanceof String text && !method.hasString(text)) return false;
        }
        return true;
    }
}

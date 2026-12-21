package com.lisheng.fasterentity.ai;

import java.lang.reflect.Method;

/**
 * Reflection helper that is safe in both dev (MCP method names) and production (SRG runtime names): callers pass
 * the MCP name and the SRG name; a declared method matches if either name and the exact parameter types match.
 */
public final class MethodOverrides {

    private MethodOverrides() {
    }

    public static boolean declares(Class<?> type, String name, String srgName, Class<?>... params) {
        for (Method method : type.getDeclaredMethods()) {
            String methodName = method.getName();
            if (!methodName.equals(name) && !methodName.equals(srgName)) {
                continue;
            }
            Class<?>[] actual = method.getParameterTypes();
            if (actual.length != params.length) {
                continue;
            }
            boolean match = true;
            for (int i = 0; i < params.length; i++) {
                if (actual[i] != params[i]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return true;
            }
        }
        return false;
    }

    /** For Forge-added methods whose names are never obfuscated. */
    public static boolean declares(Class<?> type, String name, Class<?>... params) {
        return declares(type, name, name, params);
    }
}

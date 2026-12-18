package cn.net.rms.confluxmap.compat;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

final class ServerAccessTest {
    @Test
    void serverAccessExposesNoClientTypesInDeclaredSignatures() {
        for (final Field field : ServerAccess.class.getDeclaredFields()) {
            assertFalse(
                field.getType().getName().startsWith("net.minecraft.client."),
                () -> "ServerAccess field must not reference client type: " + field
            );
        }
        for (final Method method : ServerAccess.class.getDeclaredMethods()) {
            assertFalse(
                method.getReturnType().getName().startsWith("net.minecraft.client."),
                () -> "ServerAccess return type must not reference client type: " + method
            );
            for (final Class<?> parameter : method.getParameterTypes()) {
                assertFalse(
                    parameter.getName().startsWith("net.minecraft.client."),
                    () -> "ServerAccess parameter must not reference client type: " + method
                );
            }
        }
    }
}

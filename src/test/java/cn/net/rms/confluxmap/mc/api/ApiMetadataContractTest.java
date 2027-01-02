package cn.net.rms.confluxmap.mc.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import cn.net.rms.confluxmap.api.ConfluxMapApi;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** Verifies the expanded fabric.mod.json advertises the independent API version accurately. */
final class ApiMetadataContractTest {
    @Test
    void fabricModMetadataMatchesIndependentApiVersion() throws Exception {
        try (InputStream stream = ApiMetadataContractTest.class.getClassLoader()
            .getResourceAsStream("fabric.mod.json")) {
            assertNotNull(stream, "fabric.mod.json must be present on the test classpath");
            final JsonObject root = new Gson().fromJson(
                new InputStreamReader(stream, StandardCharsets.UTF_8),
                JsonObject.class
            );
            final String modVersion = root.get("version").getAsString();
            final JsonObject apiMeta = root.getAsJsonObject("custom")
                .getAsJsonObject("confluxmap:api");

            assertNotNull(apiMeta, "custom.confluxmap:api metadata must exist");
            final String advertisedApiVersion = apiMeta.get("version").getAsString();
            assertEquals(String.valueOf(ConfluxMapApi.API_VERSION), advertisedApiVersion);
            assertEquals("experimental", apiMeta.get("state").getAsString());
            assertNotEquals(modVersion, advertisedApiVersion);
        }
    }
}

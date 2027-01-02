package com.ghostchu.peerbanhelper;

import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import org.bspfsystems.yamlconfiguration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ExternalSwitchTest {
    private final List<String> propertiesToClear = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (String key : propertiesToClear) {
            System.clearProperty(key);
        }
        propertiesToClear.clear();
    }

    private void setProp(String key, String value) {
        propertiesToClear.add(key);
        System.setProperty(key, value);
    }

    @Test
    void allEnumKeysAreNonBlankAndUnique() {
        Set<String> seen = new HashSet<>();
        for (ExternalSwitch sw : ExternalSwitch.values()) {
            assertNotNull(sw.getKey(), () -> sw.name() + " key must not be null");
            assertFalse(sw.getKey().isBlank(), () -> sw.name() + " key must not be blank");
            assertTrue(seen.add(sw.getKey()), () -> "Duplicate key found: " + sw.getKey() + " on " + sw.name());
        }
    }

    @Test
    void enumInstanceMethodsParseSystemPropertiesAndDefaults() {
        setProp(ExternalSwitch.PORT.getKey(), "9999");
        setProp(ExternalSwitch.DEMO_MODE.getKey(), "true");
        setProp(ExternalSwitch.SENTRY_SAMPLE_RATE.getKey(), "0.75");
        setProp(ExternalSwitch.MODULE_MATCH_CACHE_TIMEOUT.getKey(), "123456789012");
        setProp(ExternalSwitch.USER_LOCALE.getKey(), "zh_CN");

        assertEquals(9999, ExternalSwitch.PORT.parseInt(8080));
        assertEquals(9999, ExternalSwitch.PORT.parseInt());
        assertTrue(ExternalSwitch.DEMO_MODE.parseBoolean(false));
        assertTrue(ExternalSwitch.DEMO_MODE.parseBoolean());
        assertEquals(0.75d, ExternalSwitch.SENTRY_SAMPLE_RATE.parseDouble(0.2d));
        assertEquals(123456789012L, ExternalSwitch.MODULE_MATCH_CACHE_TIMEOUT.parseLong(10L));
        assertEquals("zh_CN", ExternalSwitch.USER_LOCALE.parseString("en_US"));

        assertNull(ExternalSwitch.ALLOW_CORS.parse());
        assertEquals("fallback", ExternalSwitch.ALLOW_CORS.parseString("fallback"));
        assertFalse(ExternalSwitch.P6SPY_ENABLE.parseBoolean());
        assertTrue(ExternalSwitch.P6SPY_ENABLE.parseBoolean(true));
        assertEquals(42, ExternalSwitch.GEOIP_CACHE_SIZE.parseInt(42));
        assertEquals(0, ExternalSwitch.GEOIP_CACHE_SIZE.parseInt());
    }

    @Test
    void stringBasedStaticMethodsContinueToWorkForDynamicKeys() {
        String dynamicKey = "pbh.test.dynamic.switch.key";
        assertNull(ExternalSwitch.parse(dynamicKey));
        assertEquals("default", ExternalSwitch.parse(dynamicKey, "default"));
        assertEquals(7, ExternalSwitch.parseInt(dynamicKey, 7));
        assertTrue(ExternalSwitch.parseBoolean(dynamicKey, true));

        setProp(dynamicKey, "42");
        assertEquals("42", ExternalSwitch.parse(dynamicKey));
        assertEquals(42, ExternalSwitch.parseInt(dynamicKey, 7));
        assertEquals(42L, ExternalSwitch.parseLong(dynamicKey, 7L));
        assertEquals(42.0d, ExternalSwitch.parseDouble(dynamicKey, 1.0d));
        assertEquals(42.0f, ExternalSwitch.parseFloat(dynamicKey, 1.0f));
        assertEquals((short) 42, ExternalSwitch.parseShort(dynamicKey, (short) 1));
        assertEquals((byte) 42, ExternalSwitch.parseByte(dynamicKey, (byte) 1));
        assertEquals('4', ExternalSwitch.parseChar(dynamicKey, 'x'));
    }

    @Test
    void allEnumConstantsHaveValidDescriptionsAndTranslations() throws Exception {
        String[] langFiles = {
                "lang/zh_cn/messages.yml",
                "lang/zh_tw/messages.yml",
                "lang/en_us/messages.yml",
                "lang/messages_fallback.yml"
        };
        List<YamlConfiguration> configs = new ArrayList<>();
        for (String path : langFiles) {
            try (InputStream is = ExternalSwitch.class.getClassLoader().getResourceAsStream(path)) {
                assertNotNull(is, () -> "Missing language resource: " + path);
                configs.add(YamlConfiguration.loadConfiguration(new InputStreamReader(is, StandardCharsets.UTF_8)));
            }
        }

        for (ExternalSwitch sw : ExternalSwitch.values()) {
            TranslationComponent desc = sw.getDescription();
            assertNotNull(desc, () -> sw.name() + " description must not be null");
            assertNotNull(desc.getKey(), () -> sw.name() + " description key must not be null");
            assertFalse(desc.getKey().isBlank(), () -> sw.name() + " description key must not be blank");
            Lang lang = assertDoesNotThrow(() -> Lang.valueOf(desc.getKey()),
                    () -> sw.name() + " description key must match a Lang constant: " + desc.getKey());
            for (int i = 0; i < langFiles.length; i++) {
                String value = configs.get(i).getString(lang.getKey());
                String file = langFiles[i];
                assertNotNull(value, () -> "Missing translation for " + lang.getKey() + " in " + file);
                assertFalse(value.isBlank(), () -> "Blank translation for " + lang.getKey() + " in " + file);
            }
        }
    }
}

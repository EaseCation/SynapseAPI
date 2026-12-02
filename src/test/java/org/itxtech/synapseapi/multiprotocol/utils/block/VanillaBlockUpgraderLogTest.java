package org.itxtech.synapseapi.multiprotocol.utils.block;

import cn.nukkit.nbt.tag.CompoundTag;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class VanillaBlockUpgraderLogTest {

    @Test
    void unsupportedBlockstateVersionWarnsOnlyOncePerVersionWithoutModifyingTag() {
        Logger logger = (Logger) LogManager.getLogger(VanillaBlockUpgrader.class);
        List<String> warnMessages = new CopyOnWriteArrayList<>();
        AbstractAppender appender = new AbstractAppender("VanillaBlockUpgraderLogTest", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == Level.WARN && event.getMessage() != null) {
                    warnMessages.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        appender.start();
        Level previousLevel = logger.getLevel();
        Configurator.setLevel(logger.getName(), Level.WARN);
        logger.addAppender(appender);
        try {
            int unknownV1 = Math.max(18176512, VanillaBlockUpgrader.getCurrentVersion() + 1001);
            int unknownV2 = unknownV1 + 1;

            for (int i = 0; i < 5; i++) {
                CompoundTag tag = new CompoundTag()
                        .putString("name", "minecraft:stone")
                        .putInt("version", unknownV1);
                VanillaBlockUpgrader.upgrade(tag, Collections.emptyList());
                assertEquals("minecraft:stone", tag.getString("name"));
                assertEquals(unknownV1, tag.getInt("version"));
            }

            for (int i = 0; i < 3; i++) {
                CompoundTag tag = new CompoundTag()
                        .putString("name", "minecraft:dirt")
                        .putInt("version", unknownV2);
                VanillaBlockUpgrader.upgrade(tag, Collections.emptyList());
                assertEquals(unknownV2, tag.getInt("version"));
            }

            long v1Warns = warnMessages.stream().filter(msg -> msg.contains(Integer.toString(unknownV1))).count();
            long v2Warns = warnMessages.stream().filter(msg -> msg.contains(Integer.toString(unknownV2))).count();
            assertEquals(1, v1Warns, "Each unsupported blockstate version must warn exactly once");
            assertEquals(1, v2Warns, "Distinct unsupported blockstate versions must each warn once");
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(logger.getName(), previousLevel);
            appender.stop();
        }
    }
}

package com.wzz.structurestool.world.structure;

import com.wzz.structurestool.Structurestool;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;

public final class StructureTemplateAccess {
    private static final Field PALETTES_FIELD = findField("f_74482_", "palettes");
    private static final Field ENTITY_INFO_LIST_FIELD = findField("f_74483_", "entityInfoList");

    private StructureTemplateAccess() {
    }

    private static Field findField(String srgName, String devName) {
        try {
            Field field = ObfuscationReflectionHelper.findField(StructureTemplate.class, srgName);
            field.setAccessible(true);
            return field;
        } catch (Exception e) {
            try {
                Field field = StructureTemplate.class.getDeclaredField(devName);
                field.setAccessible(true);
                return field;
            } catch (Exception fallbackException) {
                Structurestool.LOGGER.warn("Unable to locate StructureTemplate.{} ({})", devName, srgName, fallbackException);
                return null;
            }
        }
    }

    @SuppressWarnings("unchecked")
    public static List<StructureTemplate.Palette> getPalettes(StructureTemplate template) {
        if (template == null || PALETTES_FIELD == null) {
            return Collections.emptyList();
        }
        try {
            Object value = PALETTES_FIELD.get(template);
            if (value instanceof List<?> list) {
                return (List<StructureTemplate.Palette>) list;
            }
        } catch (Exception e) {
            Structurestool.LOGGER.error("Failed to read StructureTemplate.palettes", e);
        }
        return Collections.emptyList();
    }

    @SuppressWarnings("unchecked")
    public static List<StructureTemplate.StructureEntityInfo> getEntityInfoList(StructureTemplate template) {
        if (template == null || ENTITY_INFO_LIST_FIELD == null) {
            return Collections.emptyList();
        }
        try {
            Object value = ENTITY_INFO_LIST_FIELD.get(template);
            if (value instanceof List<?> list) {
                return (List<StructureTemplate.StructureEntityInfo>) list;
            }
        } catch (Exception e) {
            Structurestool.LOGGER.error("Failed to read StructureTemplate.entityInfoList", e);
        }
        return Collections.emptyList();
    }

    public static void clearTemplate(StructureTemplate template) {
        if (template == null) {
            return;
        }
        try {
            List<StructureTemplate.Palette> palettes = getPalettes(template);
            if (!palettes.isEmpty()) {
                palettes.clear();
            }
        } catch (UnsupportedOperationException ignored) {
        }
        try {
            List<StructureTemplate.StructureEntityInfo> entities = getEntityInfoList(template);
            if (!entities.isEmpty()) {
                entities.clear();
            }
        } catch (UnsupportedOperationException ignored) {
        }
    }
}

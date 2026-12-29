package com.wzz.structurestool.init;

import com.wzz.structurestool.Structurestool;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.RegistryObject;

public class ModCreativeTabs {
    public static final DeferredRegister<CreativeModeTab> CREATIVE_MODE_TABS =
            DeferredRegister.create(Registries.CREATIVE_MODE_TAB, Structurestool.MODID);

    public static final RegistryObject<CreativeModeTab> STRUCTURES_TOOL_TAB =
            CREATIVE_MODE_TABS.register("structurestool_tab", () -> CreativeModeTab.builder()
                    .title(Component.translatable("itemGroup.structurestool"))
                    .withTabsBefore(CreativeModeTabs.COMBAT)
                    .icon(() -> ModItems.STRUCTURE_TOOLS.get().getDefaultInstance())
                    .displayItems((parameters, output) -> output.accept(ModItems.STRUCTURE_TOOLS.get()))
                    .build());

    public static void register(IEventBus eventBus) {
        CREATIVE_MODE_TABS.register(eventBus);
    }
}

package com.wzz.structurestool.init;

import com.wzz.structurestool.Structurestool;
import com.wzz.structurestool.item.StructureToolSaveItem;
import net.minecraft.world.item.Item;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

public class ModItems {
    public static final DeferredRegister<Item> ITEMS =
            DeferredRegister.create(ForgeRegistries.ITEMS, Structurestool.MODID);

    public static final RegistryObject<Item> STRUCTURE_TOOLS =
            ITEMS.register("structure_tools", StructureToolSaveItem::new);

    public static void register(IEventBus eventBus) {
        ITEMS.register(eventBus);
    }
}

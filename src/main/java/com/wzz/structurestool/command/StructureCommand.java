package com.wzz.structurestool.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.wzz.structurestool.Structurestool;
import com.wzz.structurestool.world.nbt.BinaryStructureFormat;
import com.wzz.structurestool.world.structure.StructureLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Rotation;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.nio.file.Path;

@Mod.EventBusSubscriber(modid = Structurestool.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public class StructureCommand {
    @SubscribeEvent
    public static void registerCommand(RegisterCommandsEvent event) {
        register(event.getDispatcher());
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
                Commands.literal("structure")
                        .then(Commands.literal("load")
                                .then(Commands.argument("name", StringArgumentType.string())
                                        .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                                .executes(ctx -> loadStructure(
                                                        ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "name"),
                                                        BlockPosArgument.getLoadedBlockPos(ctx, "pos")
                                                ))
                                        )
                                )
                        )
                        .then(Commands.literal("toStrc")
                                .then(Commands.argument("mainNbtFile", StringArgumentType.string())
                                        .then(Commands.argument("outputDir", StringArgumentType.string())
                                                .executes(ctx -> {
                                                    BinaryStructureFormat.convertAllNBTToBinary(
                                                            Path.of(StringArgumentType.getString(ctx, "mainNbtFile")),
                                                            Path.of(StringArgumentType.getString(ctx, "outputDir")),
                                                            2
                                                    );
                                                    ctx.getSource().sendSuccess(() -> Component.literal("§aNBT 转换任务已完成"), false);
                                                    return 1;
                                                })
                                        )
                                )
                        )
                        .then(Commands.literal("loadStrc")
                                .then(Commands.argument("mainNbtFile", StringArgumentType.string())
                                        .executes(ctx -> {
                                            CommandSourceStack source = ctx.getSource();
                                            String name = StringArgumentType.getString(ctx, "mainNbtFile");
                                            BlockPos pos = BlockPos.containing(source.getPosition());
                                            if (StructureLoader.beginLoading(
                                                    source.getLevel(),
                                                    source.getPlayer(),
                                                    name,
                                                    pos,
                                                    Rotation.NONE,
                                                    null,
                                                    true
                                            )) {
                                                source.sendSuccess(() -> Component.literal("§a开始加载结构 " + name), false);
                                                return 1;
                                            }
                                            source.sendFailure(Component.literal("§c加载失败"));
                                            return 0;
                                        })
                                )
                        )
                        .then(Commands.literal("mode")
                                .then(Commands.literal("fast")
                                        .executes(ctx -> {
                                            StructureLoader.useConcurrentMode = true;
                                            ctx.getSource().sendSuccess(() -> Component.literal("§a结构加载模式已切换为: 并发快速模式 (fast)"), false);
                                            return 1;
                                        })
                                )
                                .then(Commands.literal("dynamic")
                                        .executes(ctx -> {
                                            StructureLoader.useConcurrentMode = false;
                                            ctx.getSource().sendSuccess(() -> Component.literal("§a结构加载模式已切换为: 动态分块模式 (dynamic)"), false);
                                            return 1;
                                        })
                                )
                        )
        );
    }

    private static int loadStructure(CommandSourceStack source, String name, BlockPos pos) {
        if (StructureLoader.beginLoading(source.getLevel(), source.getPlayer(), name, pos, false)) {
            source.sendSuccess(() -> Component.literal("§a开始加载结构 " + name), false);
            return 1;
        }
        source.sendFailure(Component.literal("§c加载失败"));
        return 0;
    }
}

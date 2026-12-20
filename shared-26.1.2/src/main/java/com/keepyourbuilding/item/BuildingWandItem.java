package com.keepyourbuilding.item;

import com.keepyourbuilding.KybCommon;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.util.function.Consumer;

public class BuildingWandItem extends Item {
    public BuildingWandItem(Properties properties) {
        super(properties);
    }

    @Override
    public boolean canDestroyBlock(ItemStack stack, BlockState state, Level level, BlockPos pos, LivingEntity entity) {
        return false;
    }

    @Override
    public InteractionResult use(Level level, Player player, InteractionHand hand) {
        if (player.isShiftKeyDown()) {
            if (level.isClientSide() && KybCommon.platform().isClientEnvironment()) {
                KybCommon.platform().openMainScreenClient();
            }
            return InteractionResult.SUCCESS;
        }
        return InteractionResult.PASS;
    }

    @Override
    public InteractionResult useOn(UseOnContext context) {
        Player player = context.getPlayer();
        if (player == null) {
            return InteractionResult.PASS;
        }
        Level level = context.getLevel();
        if (player.isShiftKeyDown()) {
            if (level.isClientSide() && KybCommon.platform().isClientEnvironment()) {
                KybCommon.platform().openMainScreenClient();
            }
            return InteractionResult.SUCCESS;
        }
        if (level.isClientSide() && KybCommon.platform().isClientEnvironment()) {
            KybCommon.platform().onWandRightClickClient(context.getClickedPos(), context.getClickedFace());
        }
        return InteractionResult.SUCCESS;
    }

    @Override
    public void appendHoverText(
            ItemStack stack,
            TooltipContext context,
            TooltipDisplay tooltipDisplay,
            Consumer<Component> tooltip,
            TooltipFlag flag
    ) {
        tooltip.accept(Component.translatable("item.keepyourbuilding.building_wand.tooltip.1").withStyle(ChatFormatting.AQUA));
        tooltip.accept(Component.translatable("item.keepyourbuilding.building_wand.tooltip.2").withStyle(ChatFormatting.GOLD));
        tooltip.accept(Component.translatable("item.keepyourbuilding.building_wand.tooltip.3").withStyle(ChatFormatting.GREEN));
        tooltip.accept(Component.translatable("item.keepyourbuilding.building_wand.tooltip.4").withStyle(ChatFormatting.GRAY));
    }
}

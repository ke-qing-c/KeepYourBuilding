package com.keepyourbuilding.item;

import com.keepyourbuilding.KybCommon;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;

/**
 * Dedicated survival-craftable trigger item ("建筑迁跃仪 / Building Anchor Wand").
 * Left-click block sets Pos 1 (handled via platform attack-block hook without breaking the block).
 * Right-click block sets Pos 2, or moves active preview anchor when a hologram preview is loaded.
 * Sneak + Right-click opens the KeepYourBuilding GUI.
 */
public class BuildingWandItem extends Item {
    public BuildingWandItem(Properties properties) {
        super(properties);
    }

    @Override
    public boolean canAttackBlock(BlockState state, Level level, BlockPos pos, Player player) {
        return false;
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        if (player.isShiftKeyDown()) {
            if (level.isClientSide && KybCommon.platform().isClientEnvironment()) {
                KybCommon.platform().openMainScreenClient();
            }
            return InteractionResultHolder.sidedSuccess(stack, level.isClientSide);
        }
        return InteractionResultHolder.pass(stack);
    }

    @Override
    public InteractionResult useOn(UseOnContext context) {
        Player player = context.getPlayer();
        if (player == null) {
            return InteractionResult.PASS;
        }
        Level level = context.getLevel();
        if (player.isShiftKeyDown()) {
            if (level.isClientSide && KybCommon.platform().isClientEnvironment()) {
                KybCommon.platform().openMainScreenClient();
            }
            return InteractionResult.sidedSuccess(level.isClientSide);
        }
        if (level.isClientSide && KybCommon.platform().isClientEnvironment()) {
            KybCommon.platform().onWandRightClickClient(context.getClickedPos(), context.getClickedFace());
        }
        return InteractionResult.sidedSuccess(level.isClientSide);
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        tooltip.add(Component.translatable("item.keepyourbuilding.building_wand.tooltip.1").withStyle(ChatFormatting.AQUA));
        tooltip.add(Component.translatable("item.keepyourbuilding.building_wand.tooltip.2").withStyle(ChatFormatting.GOLD));
        tooltip.add(Component.translatable("item.keepyourbuilding.building_wand.tooltip.3").withStyle(ChatFormatting.GREEN));
        tooltip.add(Component.translatable("item.keepyourbuilding.building_wand.tooltip.4").withStyle(ChatFormatting.GRAY));
    }
}

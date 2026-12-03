package me.apika.apikaprobe.gametest;

import java.util.List;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;

/**
 * The furnace ticker gate drops the ticker of an empty furnace. Every way
 * of filling a furnace has to bring the ticker back, or the furnace sits
 * there with fuel and input and never smelts. One test per way; each one
 * passes when an iron ingot shows up in the output slot.
 */
public class FurnaceGateGameTest {
	private static final BlockPos FURNACE = new BlockPos(4, 1, 4);
	private static final String ITEMS =
			"{Items:[{Slot:0b,id:\"minecraft:raw_iron\",count:1},{Slot:1b,id:\"minecraft:coal\",count:1}]}";

	@GameTest(maxTicks = 300)
	public void filledWithDataMerge(GameTestHelper helper) {
		helper.setBlock(FURNACE, Blocks.FURNACE);
		BlockPos at = helper.absolutePos(FURNACE);
		run(helper, "data merge block " + coords(at) + " " + ITEMS);
		expectFilledThenSmelted(helper, FURNACE);
	}

	@GameTest(maxTicks = 300)
	public void placedWithBlockEntityData(GameTestHelper helper) {
		BlockPos at = helper.absolutePos(FURNACE);
		run(helper, "setblock " + coords(at) + " minecraft:furnace" + ITEMS);
		expectFilledThenSmelted(helper, FURNACE);
	}

	@GameTest(maxTicks = 300)
	public void filledWithItemReplace(GameTestHelper helper) {
		helper.setBlock(FURNACE, Blocks.FURNACE);
		BlockPos at = helper.absolutePos(FURNACE);
		run(helper, "item replace block " + coords(at) + " container.0 with minecraft:raw_iron");
		run(helper, "item replace block " + coords(at) + " container.1 with minecraft:coal");
		expectFilledThenSmelted(helper, FURNACE);
	}

	@GameTest(maxTicks = 300)
	public void clonedWhileFilled(GameTestHelper helper) {
		BlockPos source = new BlockPos(2, 1, 2);
		helper.setBlock(source, Blocks.FURNACE);
		AbstractFurnaceBlockEntity original = helper.getBlockEntity(source, AbstractFurnaceBlockEntity.class);
		original.setItem(0, new ItemStack(Items.RAW_IRON));
		original.setItem(1, new ItemStack(Items.COAL));
		BlockPos from = helper.absolutePos(source);
		BlockPos to = helper.absolutePos(FURNACE);
		run(helper, "clone " + coords(from) + " " + coords(from) + " " + coords(to));
		expectFilledThenSmelted(helper, FURNACE);
	}

	@GameTest(maxTicks = 300)
	public void placedFromAnItemWithContents(GameTestHelper helper) {
		helper.setBlock(FURNACE.below(), Blocks.STONE);
		ItemStack stack = new ItemStack(Items.FURNACE);
		stack.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
				List.of(new ItemStack(Items.RAW_IRON), new ItemStack(Items.COAL))));
		Player player = helper.makeMockPlayer(GameType.SURVIVAL);
		// The placement reads the stack from the player's hand.
		player.setItemInHand(InteractionHand.MAIN_HAND, stack);
		helper.placeAt(player, stack, FURNACE.below(), Direction.UP);
		expectFilledThenSmelted(helper, FURNACE);
	}

	@GameTest(maxTicks = 300)
	public void fedByHoppers(GameTestHelper helper) {
		helper.setBlock(FURNACE, Blocks.FURNACE);
		BlockPos top = FURNACE.above();
		BlockPos side = FURNACE.west();
		helper.setBlock(top, Blocks.HOPPER.defaultBlockState().setValue(HopperBlock.FACING, Direction.DOWN));
		helper.setBlock(side, Blocks.HOPPER.defaultBlockState().setValue(HopperBlock.FACING, Direction.EAST));
		helper.getBlockEntity(top, HopperBlockEntity.class).setItem(0, new ItemStack(Items.RAW_IRON));
		helper.getBlockEntity(side, HopperBlockEntity.class).setItem(0, new ItemStack(Items.COAL));
		expectSmelted(helper, FURNACE);
	}

	private static void expectFilledThenSmelted(GameTestHelper helper, BlockPos pos) {
		AbstractFurnaceBlockEntity furnace = helper.getBlockEntity(pos, AbstractFurnaceBlockEntity.class);
		if (!furnace.getItem(0).is(Items.RAW_IRON) || !furnace.getItem(1).is(Items.COAL)) {
			throw helper.assertionException("the furnace was not filled, the test checks nothing");
		}
		expectSmelted(helper, pos);
	}

	private static void expectSmelted(GameTestHelper helper, BlockPos pos) {
		helper.succeedWhen(() -> {
			AbstractFurnaceBlockEntity furnace = helper.getBlockEntity(pos, AbstractFurnaceBlockEntity.class);
			if (!furnace.getItem(2).is(Items.IRON_INGOT)) {
				throw helper.assertionException("no iron ingot in the output slot");
			}
		});
	}

	private static String coords(BlockPos pos) {
		return pos.getX() + " " + pos.getY() + " " + pos.getZ();
	}

	private static void run(GameTestHelper helper, String command) {
		ServerLevel level = helper.getLevel();
		MinecraftServer server = level.getServer();
		server.getCommands().performPrefixedCommand(
				server.createCommandSourceStack().withLevel(level).withSuppressedOutput(), command);
	}
}

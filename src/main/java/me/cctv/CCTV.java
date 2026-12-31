package me.cctv;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.level.block.Block;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;
import java.io.*;
import java.nio.file.*;
import java.util.*;

public class CCTV implements ModInitializer {
    // "c:pos" -> "yaw@pitch", "m:pos" -> "pos;pos;..."
    private final Properties links = new Properties();
    private final Map<UUID, String> linking = new HashMap<>();
    private final List<Runnable> nextTick = new ArrayList<>();
    private final Map<UUID, Session> sessions = new HashMap<>();

    private static class Session {
        ServerPlayer player; ArmorStand eye; ServerLevel home;
        double x, y, z; float yaw, pitch; GameType mode; int ticks; String cam;
    }

    @Override public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(this::load);
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> new ArrayList<>(sessions.values()).forEach(v -> stop(v.player)));
        ServerPlayConnectionEvents.DISCONNECT.register((h, s) -> { linking.remove(h.getPlayer().getUUID()); stop(h.getPlayer()); });

        CommandRegistrationCallback.EVENT.register((d, access, env) -> d.register(Commands.literal("cctv")
            .executes(c -> {
                ServerPlayer p = c.getSource().getPlayerOrException();
                if (!c.getSource().getServer().getPlayerList().isOp(p.nameAndId())) {
                    say(p, "Sirf OP ye command use kar sakta hai");
                    return 0;
                }
                give(p, new ItemStack(Items.OBSERVER, 8), "CCTV Camera");
                give(p, new ItemStack(Items.LODESTONE), "CCTV Monitor");
                return 1;
            })));

        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!(player instanceof ServerPlayer p)) return InteractionResult.PASS;
            if (sessions.containsKey(p.getUUID())) return InteractionResult.FAIL;
            BlockPos pos = hit.getBlockPos();
            String k = key(p.level(), pos);
            if (hand == InteractionHand.MAIN_HAND && links.containsKey("m:" + k)) {
                if (p.isShiftKeyDown()) {
                    linking.put(p.getUUID(), "m:" + k);
                    say(p, "Link mode ON: ab har camera par right-click karo");
                } else {
                    linking.remove(p.getUUID());
                    open(p, "m:" + k);
                }
                return InteractionResult.SUCCESS;
            }
            String mon = linking.get(p.getUUID());
            if (hand == InteractionHand.MAIN_HAND && mon != null && links.containsKey(mon) && links.containsKey("c:" + k)) {
                List<String> cams = cameras(mon);
                if (!cams.contains(k) && cams.size() < 54) cams.add(k);
                links.setProperty(mon, String.join(";", cams));
                save(p.level().getServer());
                say(p, "Camera connected! Total: " + cams.size());
                return InteractionResult.SUCCESS;
            }
            // Camera ya Monitor item lagaya gaya
            ItemStack held = p.getItemInHand(hand);
            String name = held.getHoverName().getString();
            boolean cam = held.is(Items.OBSERVER) && name.equals("CCTV Camera");
            if (cam || held.is(Items.LODESTONE) && name.equals("CCTV Monitor")) {
                BlockPos at = world.getBlockState(pos).canBeReplaced() ? pos : pos.relative(hit.getDirection());
                var block = cam ? Blocks.OBSERVER : Blocks.LODESTONE;
                if (world.getBlockState(at).is(block)) return InteractionResult.PASS;
                ServerLevel level = p.level();
                float yaw = p.getYRot() + 180;
                nextTick.add(() -> {
                    if (!level.getBlockState(at).is(block)) return;
                    links.setProperty((cam ? "c:" : "m:") + key(level, at), cam ? yaw + "@20" : "");
                    save(level.getServer());
                });
            }
            return InteractionResult.PASS;
        });

        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, be) -> {
            if (!(world instanceof ServerLevel level)) return true;
            String k = key(level, pos);
            boolean cam = state.is(Blocks.OBSERVER) && links.containsKey("c:" + k);
            if (!cam && !(state.is(Blocks.LODESTONE) && links.containsKey("m:" + k))) return true;
            links.remove((cam ? "c:" : "m:") + k);
            save(level.getServer());
            level.destroyBlock(pos, false);
            Block.popResource(level, pos, named(new ItemStack(cam ? Items.OBSERVER : Items.LODESTONE),
                cam ? "CCTV Camera" : "CCTV Monitor"));
            return false;
        });

        // Character par hit hua to player camera se bahar aa jayega
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            for (Session v : new ArrayList<>(sessions.values()))
                if (entity.entityTags().contains(tag(v.player))) {
                    nextTick.add(() -> stop(v.player));
                    return false;
                }
            return true;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            List<Runnable> tasks = new ArrayList<>(nextTick);
            nextTick.clear();
            tasks.forEach(Runnable::run);
            for (Session s : new ArrayList<>(sessions.values())) {
                s.ticks++;
                if (s.ticks == 10) s.player.setCamera(s.eye);
                if (s.ticks <= 10) continue;
                if (s.player.getCamera() != s.eye) { stop(s.player); continue; } // Shift dabaya
                var in = s.player.getLastClientInput();
                float yaw = s.eye.getYRot() + (in.right() ? 3 : 0) - (in.left() ? 3 : 0);
                float pitch = s.eye.getXRot() + (in.backward() ? 2 : 0) - (in.forward() ? 2 : 0);
                turn(s.eye, yaw, Math.max(-80, Math.min(80, pitch)));
            }
        });
    }

    private static ItemStack named(ItemStack stack, String name) {
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(name));
        return stack;
    }

    private static void give(ServerPlayer p, ItemStack stack, String name) { p.getInventory().add(named(stack, name)); }

    private static String key(ServerLevel l, BlockPos pos) {
        return l.dimension().identifier() + "," + pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }

    private void open(ServerPlayer p, String mon) {
        List<String> cams = cameras(mon);
        cams.removeIf(c -> !links.containsKey("c:" + c));
        SimpleContainer box = new SimpleContainer(54);
        for (int i = 0; i < cams.size(); i++)
            box.setItem(i, named(new ItemStack(Items.OBSERVER), "Camera " + (i + 1) + " (" + cams.get(i) + ")"));
        p.openMenu(new SimpleMenuProvider((id, inv, pl) -> new Menu(id, inv, box, cams), Component.literal("CCTV Monitor")));
    }

    private class Menu extends ChestMenu {
        private final List<String> cams;
        Menu(int id, Inventory inv, SimpleContainer box, List<String> cams) {
            super(MenuType.GENERIC_9x6, id, inv, box, 6);
            this.cams = cams;
        }
        // Items bahar nahi nikalne dete, sirf camera chunte hain
        @Override public void clicked(int slot, int button, ContainerInput input, Player player) {
            if (slot >= 0 && slot < cams.size() && player instanceof ServerPlayer p)
                nextTick.add(() -> { p.closeContainer(); view(p, cams.get(slot)); });
            sendAllDataToRemote();
        }
        @Override public ItemStack quickMoveStack(Player player, int slot) { return ItemStack.EMPTY; }
    }

    private static void say(ServerPlayer p, String text) { p.sendSystemMessage(Component.literal(text)); }

    private static void turn(ArmorStand eye, float yaw, float pitch) {
        eye.setYRot(yaw);
        eye.setYHeadRot(yaw);
        eye.setXRot(pitch);
    }

    private List<String> cameras(String mon) {
        List<String> list = new ArrayList<>(Arrays.asList(links.getProperty(mon, "").split(";")));
        list.removeIf(String::isEmpty);
        return list;
    }

    private void view(ServerPlayer p, String k) {
        if (sessions.containsKey(p.getUUID()) || !links.containsKey("c:" + k)) return;
        String[] cam = links.getProperty("c:" + k).split("@");
        String[] a = k.split(",");
        MinecraftServer server = p.level().getServer();
        ServerLevel level = null;
        for (ServerLevel l : server.getAllLevels())
            if (l.dimension().identifier().toString().equals(a[0])) level = l;
        if (level == null) return;
        BlockPos pos = new BlockPos(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
        if (!level.getBlockState(pos).is(Blocks.OBSERVER)) { say(p, "Ye camera toot chuka hai"); return; }
        float yaw = Float.parseFloat(cam[0]), pitch = Float.parseFloat(cam[1]);
        double r = Math.toRadians(yaw);
        double x = pos.getX() + 0.5 - Math.sin(r) * 0.75, y = pos.getY() + 0.5, z = pos.getZ() + 0.5 + Math.cos(r) * 0.75;

        Session s = new Session();
        s.cam = k; s.player = p; s.home = p.level(); s.x = p.getX(); s.y = p.getY(); s.z = p.getZ();
        s.yaw = p.getYRot(); s.pitch = p.getXRot(); s.mode = p.gameMode.getGameModeForPlayer();

        // Aapki jagah par khada character
        run(server, "execute in " + s.home.dimension().identifier() + " run summon minecraft:mannequin "
            + s.x + " " + s.y + " " + s.z + " {Tags:[\"" + tag(p) + "\"],profile:\"" + p.getScoreboardName()
            + "\",immovable:1b}");

        p.setGameMode(GameType.SPECTATOR);
        p.teleportTo(level, x, y, z, Set.of(), yaw, pitch, true);
        s.eye = new ArmorStand(level, x, y, z);
        s.eye.setPos(x, y - s.eye.getEyeHeight(), z);
        s.eye.setInvisible(true);
        s.eye.setNoGravity(true);
        turn(s.eye, yaw, pitch);
        level.addFreshEntity(s.eye);
        sessions.put(p.getUUID(), s);
        say(p, "W/S Up/Down, A/D Left/Right, Shift exit");
    }

    private void stop(ServerPlayer p) {
        Session s = sessions.remove(p.getUUID());
        if (s == null) return;
        if (links.containsKey("c:" + s.cam)) {
            links.setProperty("c:" + s.cam, s.eye.getYRot() + "@" + s.eye.getXRot());
            save(p.level().getServer());
        }
        p.setCamera(p);
        s.eye.discard();
        p.teleportTo(s.home, s.x, s.y, s.z, Set.of(), s.yaw, s.pitch, true);
        p.setGameMode(s.mode);
        run(p.level().getServer(), "kill @e[tag=" + tag(p) + "]");
    }

    private static String tag(ServerPlayer p) { return "cctv_" + p.getUUID().toString().replace("-", ""); }

    private static void run(MinecraftServer server, String command) {
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(), command);
    }

    private static Path file(MinecraftServer s) { return s.getWorldPath(LevelResource.ROOT).resolve("cctv.properties"); }

    private void load(MinecraftServer server) {
        links.clear();
        if (!Files.exists(file(server))) return;
        try (Reader r = Files.newBufferedReader(file(server))) { links.load(r); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private void save(MinecraftServer server) {
        try (Writer w = Files.newBufferedWriter(file(server))) { links.store(w, "CCTV"); }
        catch (IOException e) { e.printStackTrace(); }
    }
}

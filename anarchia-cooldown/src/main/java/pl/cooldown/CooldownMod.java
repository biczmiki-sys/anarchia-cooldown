package pl.cooldown;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.event.client.player.ClientPreAttackCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.item.ItemStack;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/** Tylko wyświetla informacje - niczego nie klika ani nie wysyła za gracza. */
public class CooldownMod implements ClientModInitializer {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String[] TYPES = {"ppm", "lpm", "jedzenie"};

    /** klucz: "typ:nazwa przedmiotu", wartość: sekundy */
    private Map<String, Integer> durations = new LinkedHashMap<>();
    private final Map<String, Timer> active = new LinkedHashMap<>();

    private ItemStack eating = ItemStack.EMPTY;
    private int eatingLeft;

    private record Timer(ItemStack icon, long endMillis) {}

    @Override
    public void onInitializeClient() {
        load();

        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (world.isClient()) start("ppm", player.getStackInHand(hand));
            return ActionResult.PASS;
        });
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (world.isClient()) start("ppm", player.getStackInHand(hand));
            return ActionResult.PASS;
        });
        UseEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (world.isClient()) start("ppm", player.getStackInHand(hand));
            return ActionResult.PASS;
        });
        ClientPreAttackCallback.EVENT.register((client, player, clickCount) -> {
            if (clickCount > 0) start("lpm", player.getStackInHand(Hand.MAIN_HAND));
            return false; // nie blokujemy ataku
        });

        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        HudElementRegistry.addLast(Identifier.of("anarchia_cooldown", "timers"),
                (context, tickCounter) -> render(context));
        registerCommands();
    }

    private static String nameOf(ItemStack stack) {
        String name = Formatting.strip(stack.getName().getString());
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    private void start(String type, ItemStack stack) {
        if (stack.isEmpty()) return;
        String key = type + ":" + nameOf(stack);
        Integer seconds = durations.get(key);
        if (seconds == null) return;

        long now = System.currentTimeMillis();
        Timer current = active.get(key);
        if (current != null && current.endMillis() > now) return; // nie resetuj trwającego

        active.put(key, new Timer(stack.copy(), now + seconds * 1000L));
    }

    /** Jedzenie i mikstury: licznik rusza dopiero po zjedzeniu/wypiciu. */
    private void tick(MinecraftClient client) {
        if (client.player == null) {
            eating = ItemStack.EMPTY;
            return;
        }
        if (client.player.isUsingItem()) {
            eating = client.player.getActiveItem().copy();
            eatingLeft = client.player.getItemUseTimeLeft();
        } else if (!eating.isEmpty()) {
            if (eatingLeft <= 1) start("jedzenie", eating);
            eating = ItemStack.EMPTY;
        }
    }

    private void render(DrawContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.options.hudHidden) return;

        long now = System.currentTimeMillis();
        active.values().removeIf(t -> t.endMillis() <= now);

        int y = 8;
        for (Timer timer : active.values()) {
            double left = (timer.endMillis() - now) / 1000.0;
            String text = timer.icon().getName().getString() + "  "
                    + String.format(Locale.ROOT, "%.1fs", left);
            context.drawItem(timer.icon(), 8, y);
            context.drawTextWithShadow(client.textRenderer, text, 28, y + 4,
                    left <= 3 ? 0xFF55FF55 : 0xFFFFFFFF);
            y += 18;
        }
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registry) -> {
            var add = literal("dodaj");
            var remove = literal("usun");
            for (String type : TYPES) {
                add.then(literal(type).then(argument("sekundy", IntegerArgumentType.integer(1, 3600))
                        .executes(ctx -> add(ctx.getSource(), type,
                                IntegerArgumentType.getInteger(ctx, "sekundy")))));
                remove.then(literal(type).executes(ctx -> remove(ctx.getSource(), type)));
            }
            dispatcher.register(literal("cd")
                    .then(add)
                    .then(remove)
                    .then(literal("lista").executes(ctx -> {
                        if (durations.isEmpty()) say(ctx.getSource(), "Lista jest pusta.");
                        durations.forEach((k, v) -> say(ctx.getSource(), k + " = " + v + "s"));
                        return 1;
                    }))
                    .then(literal("reset").executes(ctx -> {
                        active.clear();
                        say(ctx.getSource(), "Wyczyszczono liczniki.");
                        return 1;
                    })));
        });
    }

    private int add(FabricClientCommandSource source, String type, int seconds) {
        ItemStack stack = source.getPlayer().getMainHandStack();
        if (stack.isEmpty()) {
            say(source, "Weź przedmiot do głównej ręki.");
            return 0;
        }
        durations.put(type + ":" + nameOf(stack), seconds);
        save();
        say(source, "Zapisano: " + nameOf(stack) + " (" + type + ") = " + seconds + "s");
        return 1;
    }

    private int remove(FabricClientCommandSource source, String type) {
        String key = type + ":" + nameOf(source.getPlayer().getMainHandStack());
        boolean removed = durations.remove(key) != null;
        active.remove(key);
        if (removed) save();
        say(source, removed ? "Usunięto." : "Nie ma takiego wpisu.");
        return 1;
    }

    private static void say(FabricClientCommandSource source, String message) {
        source.sendFeedback(Text.literal("[CD] " + message));
    }

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("anarchia-cooldown.json");
    }

    private void load() {
        if (!Files.exists(file())) return;
        try {
            Map<String, Integer> read = GSON.fromJson(
                    Files.readString(file(), StandardCharsets.UTF_8),
                    new TypeToken<LinkedHashMap<String, Integer>>() {}.getType());
            if (read != null) durations = read;
        } catch (IOException | RuntimeException e) {
            System.err.println("[CD] Błąd odczytu konfiguracji: " + e.getMessage());
        }
    }

    private void save() {
        try {
            Files.writeString(file(), GSON.toJson(durations), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[CD] Błąd zapisu konfiguracji: " + e.getMessage());
        }
    }
}

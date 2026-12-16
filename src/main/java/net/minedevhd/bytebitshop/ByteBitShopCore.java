package net.minedevhd.bytebitshop;

import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.GuiChat;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.entity.boss.BossStatus;
import net.minecraft.client.settings.KeyBinding;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.client.registry.ClientRegistry;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minedevhd.bytebitshop.api.ByteBitApiClient;
import net.minedevhd.bytebitshop.api.NtpClock;
import net.minedevhd.bytebitshop.api.PlayerCertificateService;
import net.minedevhd.bytebitshop.command.ByteBitShopCommand;
import net.minedevhd.bytebitshop.gui.ClassicShopGui;
import net.minedevhd.bytebitshop.model.ShopBot;
import net.minedevhd.bytebitshop.runtime.BotRegistry;
import net.minedevhd.bytebitshop.runtime.PaymentQueue;
import net.minedevhd.bytebitshop.util.Chat;
import org.lwjgl.input.Keyboard;

public final class ByteBitShopCore {
    public static final String VERSION = "1.1.1";
    private static final ByteBitShopCore INSTANCE = new ByteBitShopCore();

    private final AtomicBoolean started = new AtomicBoolean(false);
    private ByteBitConfig config;
    private BotRegistry registry;
    private PaymentQueue paymentQueue;
    private NtpClock clock;
    private KeyBinding openKey;
    private int tickCounter;
    private OpenRequest pendingOpen;

    private static final long OPEN_TIMEOUT_NANOS = 45_000_000_000L;

    private static final class OpenRequest {
        final WorldClient world;
        final EntityPlayerSP player;
        final long startedAt = System.nanoTime();
        ShopBot bot;
        boolean waitingForSources;

        OpenRequest(Minecraft mc) {
            world = mc.theWorld;
            player = mc.thePlayer;
        }

        boolean matches(Minecraft mc) {
            return world == mc.theWorld && player == mc.thePlayer;
        }
    }

    public static ByteBitShopCore get() {
        return INSTANCE;
    }

    private ByteBitShopCore() {}

    public void start(String loader) {
        if (!started.compareAndSet(false, true)) return;

        config = ByteBitConfig.load();
        clock = new NtpClock();
        PlayerCertificateService certificates = new PlayerCertificateService();
        ByteBitApiClient api = new ByteBitApiClient(config, certificates, clock);
        registry = new BotRegistry(config, api);
        paymentQueue = new PaymentQueue(config);

        openKey = new KeyBinding("Byte & Bit Shop öffnen", config.openKeyCode, "ByteBitShop");
        ClientRegistry.registerKeyBinding(openKey);
        ClientCommandHandler.instance.registerCommand(new ByteBitShopCommand(this));
        FMLCommonHandler.instance().bus().register(this);
        MinecraftForge.EVENT_BUS.register(this);

        clock.syncAsync();
        registry.refreshSources(null);
    }

    public void stop() {
        if (!started.compareAndSet(true, false)) return;
        pendingOpen = null;
        try { FMLCommonHandler.instance().bus().unregister(this); } catch (Throwable ignored) {}
        try { MinecraftForge.EVENT_BUS.unregister(this); } catch (Throwable ignored) {}
        if (paymentQueue != null && paymentQueue.isBusy()) paymentQueue.cancel();
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !started.get()) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (paymentQueue != null) paymentQueue.tick();
        // Drain the hotkey, but never let Enter inside chat or another GUI
        // open a shop or replace the current screen.
        while (openKey != null && openKey.isPressed()) {
            if (!mc.isGamePaused() && mc.currentScreen == null
                && mc.theWorld != null && mc.thePlayer != null)
                openNearbyShop();
        }

        // GuiChat closes itself after dispatching a client command. Opening
        // directly in processCommand would be overwritten by that close.
        processOpenRequest(mc);

        if (mc.isGamePaused()) return;
        tickCounter++;
        if (registry != null && tickCounter % 10 == 0) registry.tickScan();
    }

    @SubscribeEvent
    public void onOverlay(RenderGameOverlayEvent.Text event) {
        if (!started.get() || config == null || !config.showHudHint || registry == null) return;
        ShopBot bot = registry.getActiveBot();
        if (bot == null) return;
        String keyName = Keyboard.getKeyName(openKey == null ? config.openKeyCode : openKey.getKeyCode());
        BossStatus.bossName = "Botshop-Gui verfügbar! [" + keyName + "]";
        BossStatus.statusBarTime = 1;
        BossStatus.healthScale = 0.0F;
    }

    public void openNearbyShop() {
        if (!started.get() || registry == null) {
            Chat.error("ByteBitShop ist nicht aktiviert.");
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.thePlayer == null || mc.theWorld == null) {
            Chat.error("Du musst auf einem Server sein.");
            return;
        }

        // A command or hotkey only queues a request. The client tick opens
        // the screen once the chat has actually been dismissed.
        if (pendingOpen == null || !pendingOpen.matches(mc))
            pendingOpen = new OpenRequest(mc);
    }

    private void processOpenRequest(Minecraft mc) {
        OpenRequest request = pendingOpen;
        if (request == null) return;
        if (!request.matches(mc)) {
            pendingOpen = null; // No late GUI after a disconnect or world change.
            return;
        }
        if (System.nanoTime() - request.startedAt >= OPEN_TIMEOUT_NANOS) {
            pendingOpen = null;
            Chat.error("Zeitüberschreitung beim Laden des Shops. Bitte erneut /babshop eingeben.");
            return;
        }
        if (mc.currentScreen != null) {
            // Chat may still be closing; other screens must not be replaced.
            if (!(mc.currentScreen instanceof GuiChat)) {
                pendingOpen = null;
                Chat.info("Shopöffnung abgebrochen, da ein anderes Menü geöffnet wurde.");
            }
            return;
        }

        if (request.bot == null) {
            ShopBot active = registry.getActiveBot();
            if (active != null && active.getLastSync() > 0
                && active.getLastError() == null
                && (!active.isSyncing() || !active.getOffers().isEmpty())) {
                // An already recognized zone must be used even if its catalog
                // is empty (not a different, merely nearby bot).
                showShop(mc, active);
                return;
            }

            ShopBot target = active != null ? active : registry.getNearestRecognizedBot(16D);
            if (target == null) {
                if (registry.isRefreshingSources()) {
                    if (!request.waitingForSources)
                        Chat.info("Bot-Liste wird geladen. Der Shop öffnet sich anschließend automatisch.");
                    request.waitingForSources = true;
                    return;
                }
                pendingOpen = null;
                Chat.error("Kein unterstützter Byte-&-Bit-Bot in der Nähe erkannt.");
                return;
            }

            request.bot = target;
            Chat.info("Lade Shopdaten von §f" + target.getName() + "§7 ...");
            registry.ensureSynced(target, true, null);
        }

        // Keep the request until the existing or newly started sync finishes.
        // No callback can be lost when a background sync is already running.
        if (request.bot.isSyncing()) return;
        showShop(mc, request.bot);
    }

    private void showShop(Minecraft mc, ShopBot bot) {
        pendingOpen = null;
        if (bot.getLastError() != null) {
            Chat.error("Shop konnte nicht geladen werden: " + bot.getLastError());
            return;
        }
        if (bot.getZone() == null) {
            Chat.error("Der Bot hat keine unterstützte Shop-Zone geliefert.");
            return;
        }
        if (config.requireBotZone && !bot.contains(mc.thePlayer.getPositionVector())) {
            Chat.error("Shopdaten gefunden, aber du stehst nicht in der Bot-Zone.");
            return;
        }
        if (bot.getOffers().isEmpty())
            Chat.info("Der Shop ist verfügbar, enthält aber derzeit keine Angebote.");
        mc.displayGuiScreen(new ClassicShopGui(this, bot));
    }

    public void refreshSources(final boolean chatFeedback) {
        if (registry == null) return;
        if (chatFeedback) Chat.info("Aktualisiere Byte-&-Bit-Botquellen ...");
        registry.refreshSources(chatFeedback ? new Runnable() {
            @Override public void run() {
                Chat.info("Botquellen aktualisiert: §f" + registry.knownBotCount() + " §7Bot(s) bekannt.");
            }
        } : null);
    }

    public ByteBitConfig getConfig() { return config; }
    public BotRegistry getRegistry() { return registry; }
    public PaymentQueue getPaymentQueue() { return paymentQueue; }
}

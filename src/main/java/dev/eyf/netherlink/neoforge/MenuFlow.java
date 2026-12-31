package dev.eyf.netherlink.neoforge;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import net.minecraft.ChatFormatting;
import net.minecraft.commands.arguments.item.ItemParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.dialog.ActionButton;
import net.minecraft.server.dialog.CommonButtonData;
import net.minecraft.server.dialog.CommonDialogData;
import net.minecraft.server.dialog.Dialog;
import net.minecraft.server.dialog.DialogAction;
import net.minecraft.server.dialog.MultiActionDialog;
import net.minecraft.server.dialog.action.CustomAll;
import net.minecraft.server.dialog.action.StaticAction;
import net.minecraft.server.dialog.body.DialogBody;
import net.minecraft.server.dialog.body.ItemBody;
import net.minecraft.server.dialog.body.PlainMessage;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * 本地菜单（全在 MC 端完成，离线可用；不消耗好感）。
 *
 * <p>三端（Paper / Fabric / NeoForge）同一份行为，文案逐字相同：触发词**整条相等**
 * （英文不区分大小写，排在唤醒词之前）、触发后就地消费不上报。聊天菜单与 G 键菜单（弹窗）是同一套导航
 * （2026-12-30）：根菜单两行五个入口「传送」「组队」（已经有队伍时叫「我的队伍」，2026-12-28 起的本地队伍，
 * 规则与文案在 TeamData）「功能」「福利」「我的好感」，每页末尾白色「返回」回上一级。「传送」页是传送到玩家 /
 * 将其他玩家传送过来（都要对方同意）/ 死亡点 / 重生点；「功能」页是末影箱（打开原版的末影箱界面）、展示手上的物品、
 * 赠送手上的物品；「福利」页是开了的免费福利（{@link Welfare}，整活，默认关，各自冷却）——
 * 「领取免费铁砧」（{@code menu-anvil-enable}）也在这一页，从头顶上方 20 格掉一个铁砧下来，
 * 冷却单独记（{@code menu-anvil-cooldown}，默认 120 秒）。重生点 = 死了会复活的地方：设过床 / 重生锚
 * 就是那儿，没设过就是主世界的世界出生点。玩家列表分页，翻页时重查在线名单，目标按名字捕获（不信序号），
 * 每行后面跟着那个玩家的好感（本人隐藏了的写明「已隐藏好感」）。
 *
 * <p>好感只有 AstrBot 知道（{@code karma_update} 推来的副本，本端只显示）。
 * 「谁隐藏了自己的好感」记在 {@code netherlink-menu-data.json}（按 UUID，重进服、重启都记得）。
 *
 * <p>按钮走 {@link ClickEvent.Custom}（见 CustomClickMixin）。
 *
 * <p>🔴 传送、展示与**赠送**共用冷却闸门（{@code menu-teleport-cooldown} 同值）——
 * 后两个是全服广播，连点会刷屏。赠送先私聊确认（写明送什么、给谁），点「确认赠送」才动东西；
 * 对方不用确认，背包满了掉在他脚边。
 *
 * <p>按钮有三种音效（2026-12-28，{@code menu-sound-click / success / fail}）：点按钮「咔」一声；办成了
 * （传送成功、展示成功、送出去了、末影箱打开）有成功音；没办成的（太频繁、对方已下线……）有失败音。
 * 声音怎么认见 {@link SoundId}（三端逐字相同）。点按钮的那一声在 {@code ActionFlow.onClick} 里放 ——
 * 菜单和队伍菜单的按钮都从那里过（AstrBot 确认卡的「确认」「取消」也在那儿，它的结果音在
 * {@code ActionFlow.executePending}）；办成 / 没办成的在这里放：没办成的提示都走 {@link #sendFail}，
 * 办成了在广播之后放。取消赠送、隐藏 / 公开好感这类中性操作只有点击音。
 *
 * <p>⚠️ 本文件与 NeoForge 端的同名文件只差包名与日志器；改任何一端时另一端同步。
 */
public final class MenuFlow {

    /** 菜单配置（NetherLinkConfig 读进来的一组）。 */
    static final class MenuConfig {
        boolean enable = true;
        List<String> triggers = List.of("菜单", "menu", "メニュー");
        String title = "✦ 菜单 ✦";
        String itemTeleportPlayer = "传送到玩家";
        String itemTeleportDeath = "传送到死亡点";
        String itemTeleportRespawn = "传送到重生点";
        String itemShowItem = "展示手上的物品";
        String itemGift = "赠送手上的物品";
        String itemTeam = TeamData.Text.DEFAULT_LABEL;
        String itemEnderChest = "末影箱";
        boolean giftEnable = true;
        boolean enderChestEnable = true;
        String itemAnvil = "领取免费铁砧";
        boolean anvilEnable = false;      // 整活项，默认关
        long anvilCooldownSec = 120L;
        boolean foodEnable = false;      // 免费福利（整活），默认关
        long foodCooldownSec = 120L;
        boolean bowEnable = false;
        long bowCooldownSec = 120L;
        boolean arrowEnable = false;
        long arrowCooldownSec = 120L;
        boolean weaponEnable = false;
        long weaponCooldownSec = 120L;
        long cooldownSec = 3L;
        int playerPageSize = 8;   // 玩家列表每页几人；0 或负数 = 不分页
        /** 三种音效；null = 不响（主类 applySounds 时按配置解析）。 */
        SoundEvent clickSound;
        SoundEvent successSound;
        SoundEvent failSound;
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** 铁砧从头顶上方第几格掉下来；也是要检查「上面没有挡」的那一段高度（含落点那一格）。 */
    private static final int ANVIL_HEIGHT = 20;
    /**
     * 缓慢 IV 的时长（tick）：20 格落地要 1.5 秒多一点，这 1.5 秒罩住大半程；最后那一小段没罩住是**特意的**
     * —— 留一点时间给玩家反应（用户 2026-12-29），别「修」成 40。
     */
    private static final int ANVIL_SLOW_TICKS = 30;
    /** 聊天版「功能」「福利」页每行最多几个按钮（再多一行放不下）。 */
    private static final int WELFARE_PER_ROW = 3;
    /** 弹窗页（根菜单与各子页）的按钮排几列。 */
    static final int DIALOG_COLUMNS = 2;

    /**
     * 「福利」页里的免费福利（整活，默认关）。按钮名和悬停文字就是玩家看到的全部：发的是什么不剧透，
     * 领到了自己看。三端的文案逐字相同。发的东西按用户给的 give 指令原文记在 {@link Give} 里，由游戏自己解析。
     * 🔴 文本组件（custom_name / item_name / lore）一律写 SNBT 复合标签 {@code {text:"…",italic:false}}：现在的原版把字符串值当字面文本，
     * {@code '{"text":…}'} 会原样显示成名字（2026-12-30 真机）。
     */
    enum Welfare {
        FOOD("免费食物", "点击领取免费食物",
                new Give("""
                        minecraft:fishing_rod[minecraft:item_model="minecraft:cooked_beef",minecraft:custom_name={text:"牛排",italic:false},minecraft:lore=[{text:"右键获取美味食物",italic:false,color:"gray"}]]
                        """, 1),
                new Give("""
                        minecraft:rabbit_stew[food={nutrition:0,saturation:0.0,can_always_eat:true},consumable={consume_seconds:3.2,on_consume_effects:[{type:"minecraft:apply_effects",effects:[{id:"minecraft:hunger",duration:40,amplifier:255}]}]},max_stack_size=99]
                        """, 99)),
        BOW("免费弓", "点击领取免费弓",
                new Give("""
                        minecraft:flint_and_steel[minecraft:item_model="minecraft:bow",minecraft:custom_name={text:"引火弓",italic:false,color:"gold"},minecraft:lore=[{text:"右键开火 · 小心走火",italic:false,color:"red"}],minecraft:max_damage=16]
                        """, 1)),
        ARROW("免费箭矢", "点击领取免费箭矢",
                new Give("""
                        minecraft:snowball[minecraft:item_model="minecraft:arrow",minecraft:item_name="箭",minecraft:max_stack_size=65]
                        """, 65)),
        WEAPON("免费武器", "点击领取免费武器",
                new Give("""
                        minecraft:wooden_hoe[item_model="minecraft:netherite_sword",custom_name={text:"「寂灭·地脉裁决」",color:"#FF3030",bold:true,italic:false},lore=[{text:"✦ 远古灾厄之刃 ✦",color:"#FF8C00",bold:true,italic:false},{text:"剑锋触土之时，地脉将回应你的挥斩",color:"#C084FC",italic:false},{text:"地脉轰鸣，群山低首",color:"gray",italic:true},{text:"◆ 未觉醒的禁忌力量",color:"#555555",italic:false}],attribute_modifiers=[{type:"minecraft:attack_damage",amount:0,operation:"add_value",id:"minecraft:base_attack_damage",slot:"mainhand",display:{type:"override",value:{text:" ∞ 攻击伤害",color:"dark_green"}}},{type:"minecraft:attack_speed",amount:-3.6,operation:"add_value",id:"minecraft:base_attack_speed",slot:"mainhand",display:{type:"hidden"}}],enchantment_glint_override=true,rarity="epic",custom_data={fake_sword:1b}]
                        """, 1));

        final String label;
        final String hover;
        /** 这一份福利里有哪几样（有的福利一次发两样）。 */
        final Give[] gives;

        Welfare(String label, String hover, Give... gives) {
            this.label = label;
            this.hover = hover;
            this.gives = gives;
        }
    }

    /** 一份福利里的一样东西：give 指令里物品那一段的原文 + 数量。原样交给游戏解析，和手敲指令发出来的一模一样。 */
    private record Give(String item, int count) {
    }

    private final MenuConfig cfg = new MenuConfig();

    /** 玩家 UUID → 上次动作毫秒时间戳。只在主线程访问，无需并发容器。 */
    private final Map<UUID, Long> lastAction = new ConcurrentHashMap<>();

    /** 玩家 UUID → 上次领铁砧成功时的毫秒时间戳。成功那一刻才记；退服不清（重进不能绕过冷却）。 */
    private final Map<UUID, Long> lastAnvil = new ConcurrentHashMap<>();

    /** 福利 →（玩家 UUID → 上次领取成功时的毫秒时间戳）。成功那一刻才记；退服不清。 */
    private final Map<Welfare, Map<UUID, Long>> lastWelfare = new EnumMap<>(Welfare.class);

    /** 不想让别人在玩家列表里看到自己好感的玩家（UUID）。只在主线程访问。 */
    private final Set<UUID> hiddenKarma = new HashSet<>();

    /** 存盘的版本号：每改一次隐藏名单加一。晚到的旧写靠它放弃，不让旧名单盖掉新的。 */
    private volatile int dataVersion;

    /** 主类接了 TeamFlow 时非 null：主菜单「组队」按钮点了去哪。 */
    private Consumer<ServerPlayer> teamOpener;

    /** 主类接上组队时非 null：这个玩家有没有队伍（有的话主菜单那颗按钮叫「我的队伍」）。 */
    private Predicate<ServerPlayer> inTeam = p -> false;

    private final MinecraftServer server;
    private final ActionFlow actions;
    private final ItemTool items;
    /** 游戏名 → 好感；AstrBot 还没推来就是 null。 */
    private final Function<String, Integer> karmaOf;
    /** 现在是否连着 AstrBot（好感查不到时决定说哪句话）。 */
    private final BooleanSupplier connectedToAstrBot;
    /** 隐藏名单的存盘文件（{@code netherlink-menu-data.json}）。 */
    private final Path dataFile;

    MenuFlow(MinecraftServer server, ActionFlow actions, ItemTool items,
             Function<String, Integer> karmaOf, BooleanSupplier connectedToAstrBot, Path dataFile) {
        this.server = server;
        this.actions = actions;
        this.items = items;
        this.karmaOf = karmaOf;
        this.connectedToAstrBot = connectedToAstrBot;
        this.dataFile = dataFile;
    }

    /** 主类接上组队（TeamFlow）：主菜单多一项「组队」，点了进 openTeamMenu。 */
    void setTeamOpener(Consumer<ServerPlayer> opener) {
        this.teamOpener = opener;
    }

    /** 接上「这个人有没有队伍」：主菜单的「组队」按钮在已经有队伍时叫「我的队伍」。不接就当谁都没有队伍。 */
    void setTeamProbe(Predicate<ServerPlayer> probe) {
        this.inTeam = probe;
    }

    /**
     * 把配置里的三个音效键套上来（{@code menu-sound-click / success / fail}）：空 = 不响；
     * 认不出的、或注册表里没有的，安静地用默认值。声音 ID 与 Paper 那种大写名都认（{@link SoundId}）。
     */
    void applySounds(String click, String success, String fail) {
        cfg.clickSound = soundOrDefault(click, NetherLinkConfig.DEFAULT_MENU_SOUND_CLICK);
        cfg.successSound = soundOrDefault(success, NetherLinkConfig.DEFAULT_MENU_SOUND_SUCCESS);
        cfg.failSound = soundOrDefault(fail, NetherLinkConfig.DEFAULT_MENU_SOUND_FAIL);
    }

    /** 配置里的一个音效 → 注册表里的声音：空 = null（不响）；认不出、或注册表里没有的用默认值。 */
    static SoundEvent soundOrDefault(String raw, String def) {
        String id = SoundId.normalize(raw);
        SoundEvent s = id == null ? null : resolveSound(id);
        return id == null || (s == null && !id.isEmpty()) ? resolveSound(SoundId.normalize(def)) : s;
    }

    /**
     * 规范化之后的一个音效（{@link SoundId#normalize} 的结果）→ 注册表里的声音；没有就 null。
     *
     * <p>带冒号的是声音 ID，直接取；大写名是 Paper 那种叫法，只能拿注册表里的声音逐个对
     * （{@link SoundId#paperName}）—— 那个名字没法靠替换字符变回 ID。
     */
    static SoundEvent resolveSound(String id) {
        if (id.isEmpty()) {
            return null;
        }
        if (id.indexOf(':') >= 0) {
            Identifier key = Identifier.tryParse(id);
            return key == null ? null : BuiltInRegistries.SOUND_EVENT.getOptional(key).orElse(null);
        }
        for (SoundEvent e : BuiltInRegistries.SOUND_EVENT) {
            Identifier k = BuiltInRegistries.SOUND_EVENT.getKey(e);
            if (k != null && SoundId.paperName(k.toString()).equals(id)) {
                return e;
            }
        }
        return null;
    }

    MenuConfig config() {
        return cfg;
    }

    /** 读隐藏名单（{@code netherlink-menu-data.json}）。没有这个文件、或它坏了，都当没人隐藏。 */
    void loadData() {
        hiddenKarma.clear();
        if (!Files.isRegularFile(dataFile)) {
            return;
        }
        try {
            JsonObject o = JsonParser.parseString(
                    Files.readString(dataFile, StandardCharsets.UTF_8)).getAsJsonObject();
            if (o.has("hidden-karma") && o.get("hidden-karma").isJsonArray()) {
                for (var e : o.getAsJsonArray("hidden-karma")) {
                    try {
                        hiddenKarma.add(UUID.fromString(e.getAsString()));
                    } catch (IllegalArgumentException ignored) {
                        // 坏了的条目跳过：一份有坏行的名单不该拖垮整个菜单
                    }
                }
            }
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("读 menu-data.json 失败（当作没人隐藏）: {}", e.getMessage());
        }
    }

    /**
     * 把隐藏名单写回文件（按 UUID 排序，同一份名单每次写出来都一样）。
     *
     * <p>🔴 **写盘不占主线程**：名单在当前线程排好序、拷成一份列表，再交给后台线程。
     * 后台线程之间不保证先后，所以带一个版本号（见 {@link #writeData}）。
     */
    private void saveData() {
        final List<String> out = new ArrayList<>();
        for (UUID id : new TreeSet<>(hiddenKarma)) {
            out.add(id.toString());
        }
        final int version = ++dataVersion;
        CompletableFuture.runAsync(() -> writeData(out, version));
    }

    /** 只在后台线程跑：把一份排好序的名单写进文件。写之前发现自己已经过时就不写。 */
    private void writeData(List<String> out, int version) {
        try {
            if (version != dataVersion) {
                return;         // 已有更新的名单在排队或已写完，这份不要盖回去
            }
            JsonObject o = new JsonObject();
            JsonArray arr = new JsonArray();
            for (String id : out) {
                arr.add(id);
            }
            o.add("hidden-karma", arr);
            Files.createDirectories(dataFile.getParent());
            Files.writeString(dataFile, GSON.toJson(o) + "\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("写 menu-data.json 失败（隐藏开关重启后会丢）: {}", e.getMessage());
        }
    }

    /** 这条聊天是不是菜单触发词（整条相等；英文不区分大小写，中文不受影响）。 */
    boolean isTrigger(String plain) {
        if (!cfg.enable || plain == null) {
            return false;
        }
        String text = plain.strip();
        for (String trigger : cfg.triggers) {
            if (trigger.equalsIgnoreCase(text)) {
                return true;
            }
        }
        return false;
    }

    /** 聊天版根菜单五个入口的悬停：与 G 键根菜单那张表（Paper 的 DialogMenu.ROOT_BUTTONS、这里的 menu.json）逐字相同（守卫比对）。 */
    static final String H_TELEPORT = "传送到玩家、死亡点、重生点，或把别人拉过来";
    static final String H_TOOLS = "末影箱、展示与赠送";
    static final String H_WELFARE = "免费福利，点开看看";
    static final String H_KARMA = "看看自己的好感，可以隐藏或公开";
    /** 聊天页底部「返回」的悬停：回根菜单 / 回上一页。 */
    static final String H_BACK_ROOT = "回到主菜单";
    static final String H_BACK_PAGE = "回到上一页";

    /**
     * 触发菜单：聊天版根菜单（主线程）。入口与 G 键菜单的根菜单同一套（2026-12-30）：三行 —— 表头；
     * 「传送」「组队」（有队伍时是「我的队伍」）「功能」；「福利」「我的好感」。每一页末尾的白色「返回」回上一级。
     */
    void openMainMenu(ServerPlayer player) {
        try {
            player.sendSystemMessage(menuHeader(cfg.title, 0xFFAA00));
            MutableComponent first = Component.literal(" ");
            first.append(menuButton(D_TELEPORT, 0x55FFFF, Component.literal(H_TELEPORT), () -> sendTeleportPage(player)))
                    .append(Component.literal(" "));
            if (teamOpener != null) {
                // 「组队」只是入口，点进去的全在 TeamFlow（弹窗）；已经有队伍的人这颗按钮叫「我的队伍」，点了直接进队伍面板
                boolean mine = inTeam.test(player);
                first.append(menuButton(mine ? TeamData.Text.MY_TEAM : cfg.itemTeam, 0x5555FF,
                                Component.literal(mine ? TeamData.Text.H_MY_TEAM_BUTTON : TeamData.Text.H_TEAM_BUTTON),
                                () -> teamOpener.accept(player)))
                        .append(Component.literal(" "));
            }
            first.append(menuButton(D_TOOLS, 0xFFFF55, Component.literal(H_TOOLS), () -> sendToolsPage(player)));
            player.sendSystemMessage(first);
            player.sendSystemMessage(Component.literal(" ")
                    .append(menuButton(D_WELFARE, 0x55FF55, Component.literal(H_WELFARE), () -> sendWelfarePage(player)))
                    .append(Component.literal(" "))
                    .append(menuButton(D_KARMA, 0xAAAAAA, Component.literal(H_KARMA), () -> sendKarmaPage(player))));
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("发送菜单失败（{}）: {}", player.getScoreboardName(), e.getMessage());
        }
    }

    /** 聊天版「传送」页：传送到玩家 / 将其他玩家传送过来 / 死亡点 / 重生点（一行两个）；底部「返回」回根菜单。 */
    private void sendTeleportPage(ServerPlayer player) {
        try {
            player.sendSystemMessage(menuHeader(D_TELEPORT, 0x55FFFF));
            sendRows(player, List.of(
                    menuButton(cfg.itemTeleportPlayer, 0x55FFFF, teleportPlayerHover(player),
                            () -> sendPlayerMenu(player, 1, ListMode.TPA)),
                    menuButton(D_TPAHERE, 0x55FFFF, Component.literal(H_D_TPAHERE),
                            () -> sendPlayerMenu(player, 1, ListMode.TPAHERE)),
                    menuButton(cfg.itemTeleportDeath, 0xFF55FF, deathHover(player), () -> teleportToDeath(player)),
                    menuButton(cfg.itemTeleportRespawn, 0x55FF55, respawnHover(player), () -> teleportToRespawn(player))), 2);
            player.sendSystemMessage(chatBack(H_BACK_ROOT, () -> openMainMenu(player)));
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("发送「传送」页失败（{}）: {}", player.getScoreboardName(), e.getMessage());
        }
    }

    /** 聊天版「功能」页：末影箱、展示、赠送在一块儿，每行 {@value #WELFARE_PER_ROW} 个按钮；底部「返回」回根菜单。 */
    private void sendToolsPage(ServerPlayer player) {
        try {
            player.sendSystemMessage(menuHeader(D_TOOLS, 0xFFFF55));
            List<Component> items = new ArrayList<>();
            if (cfg.enderChestEnable) {
                // 末影箱：打开的就是原版那个界面，里面是自己的东西
                items.add(menuButton(cfg.itemEnderChest, 0xAA00AA,
                        Component.literal("打开自己的末影箱"), () -> openEnderChest(player)));
            }
            items.add(menuButton(cfg.itemShowItem, 0xFFFF55,
                    Component.literal("把手上的物品展示给全服"), () -> showHeldItem(player)));
            if (cfg.giftEnable) {
                items.add(menuButton(cfg.itemGift, 0xFFFF55,
                        Component.literal("把手上的整组物品送给在线的玩家，对方不用确认"),
                        () -> sendPlayerMenu(player, 1, ListMode.GIFT)));
            }
            sendRows(player, items, WELFARE_PER_ROW);
            player.sendSystemMessage(chatBack(H_BACK_ROOT, () -> openMainMenu(player)));
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("发送「功能」页失败（{}）: {}", player.getScoreboardName(), e.getMessage());
        }
    }

    /**
     * 聊天版「福利」页：开了的免费福利跟在后面，每行 {@value #WELFARE_PER_ROW} 个按钮；一项都没开就直说。
     * 福利按钮的悬停只有一句「点击领取……」：发的是什么不剧透（彩蛋），领到了自己看。
     */
    private void sendWelfarePage(ServerPlayer player) {
        try {
            player.sendSystemMessage(menuHeader(D_WELFARE, 0x55FF55));
            List<Component> items = new ArrayList<>();
            for (Welfare w : Welfare.values()) {
                if (welfareEnabled(w)) {
                    items.add(menuButton(w.label, 0x55FF55,
                            Component.literal(w.hover), () -> giveWelfare(player, w)));
                }
            }
            if (cfg.anvilEnable) {
                // 整活：天上掉铁砧。默认关着，想要的服务器自己打开
                items.add(menuButton(cfg.itemAnvil, 0x55FF55,
                        Component.literal("点击派送铁砧"), () -> dropAnvil(player)));
            }
            if (items.isEmpty()) {
                player.sendSystemMessage(Component.literal("  " + D_NO_WELFARE).withStyle(ChatFormatting.GRAY));
            }
            sendRows(player, items, WELFARE_PER_ROW);
            player.sendSystemMessage(chatBack(H_BACK_ROOT, () -> openMainMenu(player)));
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("发送「福利」页失败（{}）: {}", player.getScoreboardName(), e.getMessage());
        }
    }

    /** 聊天版「我的好感」页：好感那一行（数值 + 隐藏 / 公开开关）；底部「返回」回根菜单。 */
    private void sendKarmaPage(ServerPlayer player) {
        try {
            player.sendSystemMessage(menuHeader(D_KARMA, 0xAAAAAA));
            sendKarmaLine(player);
            player.sendSystemMessage(chatBack(H_BACK_ROOT, () -> openMainMenu(player)));
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("发送「我的好感」页失败（{}）: {}", player.getScoreboardName(), e.getMessage());
        }
    }

    /** 聊天页的按钮每行几个往下排（默认聊天宽度放不下更多），每行前后各一个空格。 */
    private static void sendRows(ServerPlayer player, List<Component> items, int perRow) {
        for (int i = 0; i < items.size(); i += perRow) {
            MutableComponent line = Component.literal(" ");
            for (Component item : items.subList(i, Math.min(items.size(), i + perRow))) {
                line.append(item).append(Component.literal(" "));
            }
            player.sendSystemMessage(line);
        }
    }

    /** 聊天页底部的白色「返回」：回哪一页由调用方给（上一级）。 */
    private Component chatBack(String hover, Runnable back) {
        return menuButton(D_BACK, 0xFFFFFF, Component.literal(hover), back);
    }

    /** 「我的好感」页里好感那一行（聊天版与弹窗版各画各的）：自己的好感（没连上 AstrBot 就说查不了，连着但还没推来就直说）
     * + 隐藏 / 公开开关。 */
    private void sendKarmaLine(ServerPlayer player) {
        Integer karma = karmaOf.apply(player.getScoreboardName());
        boolean hidden = hiddenKarma.contains(player.getUUID());
        player.sendSystemMessage(Component.literal("")
                .append(styled("  你的好感：", 0xAAAAAA, false))
                .append(karma == null
                        ? styled(connectedToAstrBot.getAsBoolean()
                                ? "还没同步，连上 AstrBot 后会更新" : "未连接服务器无法查询", 0x555555, false)
                        : styled(String.valueOf(karma), karmaColor(karma), false))
                .append(Component.literal("   "))
                .append(menuButton(hidden ? "公开我的好感" : "隐藏我的好感", 0xAAAAAA,
                        Component.literal(hidden ? "点一下：别人在玩家列表里就能看到你的好感"
                                : "点一下：别人在玩家列表里就看不到你的好感"),
                        () -> {
                            toggleKarmaHidden(player);
                            sendKarmaPage(player);   // 重开本页，「返回」还在
                        })));
    }

    /** 切换「别人能不能在玩家列表里看到我的好感」：存盘、说一句。之后重开哪一页（聊天版 / 弹窗版）由调用方定。 */
    private void toggleKarmaHidden(ServerPlayer player) {
        UUID id = player.getUUID();
        boolean hidden = !hiddenKarma.contains(id);
        if (hidden) {
            hiddenKarma.add(id);
        } else {
            hiddenKarma.remove(id);
        }
        saveData();
        player.sendSystemMessage(Component.literal(hidden
                ? "已隐藏：别人在玩家列表里看不到你的好感。"
                : "已公开：别人在玩家列表里能看到你的好感。").withStyle(ChatFormatting.GRAY));
    }

    /**
     * 表头一行：标题在正中，两边各一串 ✦（用户要求，2026-12-27：标题不许顶在最左边）。
     * 两边星星一样多，标题长短只决定整行多长，不决定它偏不偏。
     */
    private static Component menuHeader(String title, int rgb) {
        return menuRule().append(styled(" " + title + " ", rgb, true)).append(menuRule());
    }

    /** 表头两侧的星星（各 8 个，合起来仍是 16 个）。 */
    private static MutableComponent menuRule() {
        return Component.literal("✦✦✦✦✦✦✦✦").withStyle(ChatFormatting.DARK_GRAY);
    }

    private static MutableComponent styled(String text, int rgb, boolean bold) {
        MutableComponent c = Component.literal(text).withStyle(style -> style.withColor(TextColor.fromRgb(rgb)));
        return bold ? c.withStyle(ChatFormatting.BOLD) : c;
    }

    /** 带一次性点击回调的按钮，文字悬停说明。 */
    private Component menuButton(String label, int rgb, Component hover, Runnable action) {
        return menuButton(label, rgb, new HoverEvent.ShowText(hover), action);
    }

    /** 同上，但悬停事件由调用方给 —— 玩家列表用 show_entity，赠送确认用 show_item。 */
    private Component menuButton(String label, int rgb, HoverEvent hover, Runnable action) {
        CompoundTag payload = new CompoundTag();
        payload.putString("k", actions.registerMenuAction(action));
        return Component.literal("[ " + label + " ]")
                .withStyle(style -> style
                        .withColor(TextColor.fromRgb(rgb))
                        .withBold(true)
                        .withClickEvent(new ClickEvent.Custom(
                                ActionFlow.CLICK_MENU, java.util.Optional.of(payload)))
                        .withHoverEvent(hover));
    }

    /** 「传送到玩家」的悬停：带上现在有几个人可以传。 */
    private Component teleportPlayerHover(ServerPlayer player) {
        int n = menuTargets(player).size();
        return Component.literal(n > 0 ? "其他在线玩家 " + n + " 人，点击选择传送目标"
                : "当前没有其他在线玩家");
    }

    /** 「传送到死亡点」的悬停：死亡点的维度与坐标；没有记录就直说。 */
    private Component deathHover(ServerPlayer player) {
        var loc = player.getLastDeathLocation();
        if (loc.isEmpty()) {
            return Component.literal("暂无死亡点记录");
        }
        GlobalPos pos = loc.get();
        if (server.getLevel(pos.dimension()) == null) {
            return Component.literal("传送到上次死亡位置（所在世界已不可用）");
        }
        BlockPos bp = pos.pos();
        return Component.literal("传送到上次死亡位置：" + pos.dimension().identifier() + " "
                + bp.getX() + " " + bp.getY() + " " + bp.getZ());
    }

    /** 在线的其他玩家（按名字排序）。每次调用重查 —— 名单随玩家进出在变。 */
    private List<ServerPlayer> menuTargets(ServerPlayer viewer) {
        List<ServerPlayer> list = new ArrayList<>();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (!p.getUUID().equals(viewer.getUUID())) {
                list.add(p);
            }
        }
        list.sort((a, b) -> a.getScoreboardName().compareTo(b.getScoreboardName()));
        return list;
    }

    /** 每页人数；0 或负数 = 不分页。 */
    private int pageSize() {
        return cfg.playerPageSize > 0 ? cfg.playerPageSize : Integer.MAX_VALUE;
    }

    private static int pageCount(int total, int size) {
        return total <= 0 ? 1 : (total - 1) / size + 1;
    }

    /**
     * 聊天版玩家列表（分页，每项一个按钮）+ 翻页与返回：传送到对方身边 / 请对方过来 / 赠送手上的物品共用一页，
     * 用途由 mode 决定（与弹窗版 showDialogPlayerList 同一套）。
     *
     * @param mode 点了名单里的人是干什么（前两种要对方同意）；「返回」回传送页，赠送的回功能页
     */
    private void sendPlayerMenu(ServerPlayer player, int page, ListMode mode) {
        try {
            List<ServerPlayer> targets = menuTargets(player);
            int total = targets.size();
            int size = pageSize();
            int pages = pageCount(total, size);
            int current = Math.min(Math.max(1, page), pages);
            player.sendSystemMessage(menuHeader(listTitle(mode), 0x55FFFF));
            if (total == 0) {
                player.sendSystemMessage(Component.literal("  当前没有其他在线玩家。")
                        .withStyle(ChatFormatting.GRAY));
            } else {
                MutableComponent info = Component.literal("  ");
                if (size != Integer.MAX_VALUE) {
                    info.append("第 " + current + "/" + pages + " 页 · ");
                }
                info.append("共 " + total + " 人在线");
                if (mode == ListMode.GIFT) {
                    ItemStack held = player.getInventory().getSelectedItem();
                    // 手上没东西也让看名单（点了会提示），但先说清楚现在送不出什么
                    info.append(held.isEmpty()
                            ? " · 你手上没有东西" : " · 将送出 " + itemText(held));
                }
                player.sendSystemMessage(info.withStyle(ChatFormatting.GRAY));
                int from = (current - 1) * size;
                int to = (int) Math.min((long) total, (long) from + size);
                for (ServerPlayer target : targets.subList(from, to)) {
                    // 🔴 把目标名字捕获进闭包，不编码序号 —— 序号会因玩家进出而错位，
                    //    名字才是身份。执行时按名字重新查。
                    final String name = target.getScoreboardName();
                    player.sendSystemMessage(Component.literal(" ")
                            .append(menuButton(name, 0x55FF55, entityHover(target, name), () -> {
                                if (mode == ListMode.GIFT) {
                                    askGift(player, name, current);
                                } else {
                                    teleportToPlayerByName(player, name, current, mode);
                                }
                            }))
                            .append(karmaSuffix(target)));
                }
            }
            MutableComponent nav = Component.literal(" ");
            if (total > 0 && current > 1) {
                nav.append(menuButton("上一页", 0x55FFFF, Component.literal("看上一页"),
                        () -> sendPlayerMenu(player, current - 1, mode)))
                        .append(Component.literal(" "));
            }
            if (total > 0 && current < pages) {
                nav.append(menuButton("下一页", 0x55FFFF, Component.literal("看下一页"),
                        () -> sendPlayerMenu(player, current + 1, mode)))
                        .append(Component.literal(" "));
            }
            // 赠送名单是从「功能」页进来的，返回回那儿；另两种回「传送」页
            nav.append(mode == ListMode.GIFT
                    ? chatBack(H_BACK_PAGE, () -> sendToolsPage(player))
                    : chatBack(H_BACK_PAGE, () -> sendTeleportPage(player)));
            player.sendSystemMessage(nav);
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("发送玩家列表失败（{}）: {}",
                    player.getScoreboardName(), e.getMessage());
        }
    }

    /** 玩家行的悬停：显示那个玩家实体本身（与物品栏里悬停玩家一致）。 */
    private static HoverEvent.ShowEntity entityHover(ServerPlayer target, String name) {
        return new HoverEvent.ShowEntity(new HoverEvent.EntityTooltipInfo(
                target.getType(), target.getUUID(), Component.literal(name)));
    }

    /** 玩家行后面的好感：AstrBot 还没说过就什么都不显示；本人隐藏了就写明。 */
    private Component karmaSuffix(ServerPlayer target) {
        if (hiddenKarma.contains(target.getUUID())) {
            return Component.literal("  已隐藏好感").withStyle(ChatFormatting.DARK_GRAY);
        }
        Integer karma = karmaOf.apply(target.getScoreboardName());
        return karma == null ? Component.empty()
                : styled("  好感 " + karma, karmaColor(karma), false);
    }

    /** 好感的颜色：不负是绿的，负了是红的。 */
    private static int karmaColor(int karma) {
        return karma >= 0 ? 0x55FF55 : 0xFF5555;
    }

    /** 冷却检查。返回 true = 这次点击可以执行。 */
    private boolean cooldownOk(ServerPlayer player) {
        if (cfg.cooldownSec <= 0) {
            return true;
        }
        long now = System.currentTimeMillis();
        Long last = lastAction.get(player.getUUID());
        if (last != null && now - last < cfg.cooldownSec * 1000L) {
            return false;
        }
        lastAction.put(player.getUUID(), now);
        return true;
    }

    /** 一组物品在聊天里的写法：`⌜名字⌝ ×数量`。名字：改过名（custom_name）用它自己的；设了原版的「物品名称」（item_name）用它；都没有用物品 ID 的短名。 */
    private static String itemText(ItemStack stack) {
        String name = "";
        if (stack.has(DataComponents.CUSTOM_NAME)) {
            name = ItemTool.plain(stack.get(DataComponents.CUSTOM_NAME));
        } else if (stack.has(DataComponents.ITEM_NAME)) {
            name = ItemTool.plain(stack.get(DataComponents.ITEM_NAME));
        }
        if (name.isEmpty()) {
            String id = ItemTool.itemId(stack);
            name = id.substring(id.indexOf(':') + 1);
        }
        return "⌜" + name + "⌝ ×" + stack.getCount();
    }

    /** 悬停用的那一件：`show_item.count` 上限 99，超了整条消息发不出去 ⇒ 夹到 99。 */
    private static HoverEvent itemHover(ItemStack stack) {
        return new HoverEvent.ShowItem(new ItemStackTemplate(
                stack.getItem().builtInRegistryHolder(),
                Math.max(1, Math.min(stack.getCount(), 99)),
                stack.getComponentsPatch()));
    }

    /** 展示手上的物品给全服（带悬停详情）。🔴 过冷却闸门（全服广播，连点=刷屏）。 */
    private void showHeldItem(ServerPlayer player) {
        if (!cooldownOk(player)) {
            sendFail(player, "展示太频繁，请稍候。");
            return;
        }
        ItemStack held = player.getInventory().getSelectedItem();
        if (held.isEmpty()) {
            sendFail(player, Component.literal("你手上没有东西。")
                    .withStyle(ChatFormatting.GRAY));
            return;
        }
        Component body = Component.literal(itemText(held))
                .withStyle(style -> style
                        .withColor(ChatFormatting.AQUA)
                        .withHoverEvent(itemHover(held)));
        Component head = Component.literal("⌜" + player.getScoreboardName() + "⌟ ")
                .withStyle(ChatFormatting.GOLD)
                .append(Component.literal("展示了一件物品  ")
                        .withStyle(ChatFormatting.WHITE));
        server.getPlayerList().broadcastSystemMessage(head.copy().append(body), false);
        playSuccess(player);
    }

    /**
     * 赠送第二层：在名单里点了某个人 → 私聊确认（东西还没动）。
     *
     * <p>把此刻手上那一组克隆下来：点「确认赠送」时手上的东西必须还是它（类型、组件、数量都一样），
     * 变了就不送 —— 名单翻了几页的工夫，玩家可能已经换了手上的东西。
     */
    private void askGift(ServerPlayer player, String targetName, int page) {
        ServerPlayer target = server.getPlayerList().getPlayerByName(targetName);
        if (target == null) {
            sendFail(player, targetName + " 已不在线。");
            sendPlayerMenu(player, page, ListMode.GIFT);   // 名单变了，顺手重开一页
            return;
        }
        ItemStack held = player.getInventory().getSelectedItem();
        if (held.isEmpty()) {
            sendFail(player, Component.literal("你手上没有东西。")
                    .withStyle(ChatFormatting.GRAY));
            return;
        }
        final ItemStack captured = held.copy();
        player.sendSystemMessage(Component.literal("")
                .append(Component.literal("把 ").withStyle(ChatFormatting.GRAY))
                .append(Component.literal(itemText(captured)).withStyle(style -> style
                        .withColor(ChatFormatting.AQUA).withHoverEvent(itemHover(captured))))
                .append(Component.literal(" 送给 ").withStyle(ChatFormatting.GRAY))
                .append(Component.literal(targetName).withStyle(ChatFormatting.GREEN))
                .append(Component.literal("？").withStyle(ChatFormatting.GRAY)));
        player.sendSystemMessage(Component.literal(" ")
                .append(menuButton("确认赠送", 0xFFFF55, itemHover(captured),
                        () -> giveHeldTo(player, targetName, captured)))
                .append(Component.literal("    "))
                .append(menuButton("取消", 0xAAAAAA, Component.literal("东西不会动"),
                        () -> player.sendSystemMessage(Component.literal("已取消，东西没有动。")
                                .withStyle(ChatFormatting.GRAY)))));
    }

    /**
     * 赠送确认：把确认时看到的那一组从手上转到对方背包，全服播报。对方不用确认。
     *
     * <p>任何一步没成（对方下线、手上的东西变了、冷却中）都**什么都不动**并如实私聊。
     */
    private void giveHeldTo(ServerPlayer player, String targetName, ItemStack captured) {
        ServerPlayer target = server.getPlayerList().getPlayerByName(targetName);
        if (target == null) {
            sendFail(player, targetName + " 已不在线。");
            return;
        }
        ItemStack held = player.getInventory().getSelectedItem();
        // isSameItemSameComponents 只比类型与组件；数量另比：手上的不能比确认时看到的还少
        if (held.isEmpty() || !ItemStack.isSameItemSameComponents(held, captured)
                || held.getCount() < captured.getCount()) {
            sendFail(player, "你手上的东西变了，没有送出。");
            return;
        }
        if (!cooldownOk(player)) {
            sendFail(player, "赠送太频繁，请稍候。");
            return;
        }
        int n = captured.getCount();
        held.shrink(n);
        if (held.isEmpty()) {
            player.getInventory().setItem(player.getInventory().getSelectedSlot(), ItemStack.EMPTY);
        }
        ItemStack gift = captured.copy();
        gift.setCount(n);
        if (!target.getInventory().add(gift)) {
            // 对方背包满了就掉在他脚边 —— 与 /give 的行为一致，不算失败
            var drop = target.createItemStackToDrop(gift.copy(), true, false);
            if (drop != null) {
                target.level().addFreshEntity(drop);
            }
        }
        server.getPlayerList().broadcastSystemMessage(Component.literal("")
                .append(Component.literal("⌜" + player.getScoreboardName() + "⌟ ")
                        .withStyle(ChatFormatting.GOLD))
                .append(Component.literal("把 ").withStyle(ChatFormatting.WHITE))
                .append(Component.literal(itemText(gift)).withStyle(style -> style
                        .withColor(ChatFormatting.AQUA).withHoverEvent(itemHover(gift))))
                .append(Component.literal(" 送给了 ").withStyle(ChatFormatting.WHITE))
                .append(Component.literal("⌜" + target.getScoreboardName() + "⌟")
                        .withStyle(ChatFormatting.GOLD)), false);
        playSuccess(player);
    }

    /** 成功播报：「玩家 已传送到 目标」（名字 Aqua，中间那句话 Yellow）。 */
    private void announceTeleport(ServerPlayer player, String targetName) {
        server.getPlayerList().broadcastSystemMessage(Component.literal("")
                .append(styled(player.getScoreboardName(), 0x55FFFF, false))
                .append(styled(" 已传送到 ", 0xFFFF55, false))
                .append(styled(targetName, 0x55FFFF, false)), false);
    }

    /** 传送失败：退冷却（没传成不罚玩家等），如实告知。 */
    private void teleportFailed(ServerPlayer player) {
        lastAction.remove(player.getUUID());
        sendFail(player, "传送没有成功（目标位置加载不出来，或被传送规则拦下）。");
    }

    /** 向某玩家发传送请求（2026-12-30 起要对方同意，不再点了就传）。对方不在线时顺手重开当前页。 */
    private void teleportToPlayerByName(ServerPlayer player, String targetName, int page, ListMode mode) {
        if (!requestTeleport(player, targetName, mode)) {
            sendPlayerMenu(player, page, mode);   // 名单变了，顺手重开一页
        }
    }

    /** 传送到上次死亡点。 */
    private void teleportToDeath(ServerPlayer player) {
        var locOpt = player.getLastDeathLocation();
        if (locOpt.isEmpty()) {
            sendFail(player, "没有死亡点记录。");
            return;
        }
        GlobalPos pos = locOpt.get();
        var level = server.getLevel(pos.dimension());
        if (level == null) {
            sendFail(player, "死亡点所在世界已不可用。");
            return;
        }
        if (!cooldownOk(player)) {
            sendFail(player, "传送太频繁，请稍候。");
            return;
        }
        var bp = pos.pos();
        var ok = player.teleportTo(level, bp.getX() + 0.5, bp.getY(), bp.getZ() + 0.5,
                java.util.Set.of(), player.getYRot(), player.getXRot(), true);
        if (ok) {
            // 死亡点那句话整体 Yellow，不带目标名
            server.getPlayerList().broadcastSystemMessage(Component.literal("")
                    .append(styled(player.getScoreboardName(), 0x55FFFF, false))
                    .append(styled(" 已传送到死亡点", 0xFFFF55, false)), false);
            playSuccess(player);
        } else {
            teleportFailed(player);
        }
    }

    /**
     * 打开自己的末影箱（2026-12-28）：和原版末影箱方块开的是同一个界面（{@code ChestMenu.threeRows}，
     * 标题也是原版那句），里面就是这个玩家的末影箱。没有冷却、不花好感、不看权限 —— 他自己的东西。
     * openMenu 回空（客户端已经不在了之类）就是没打开，如实说一句。
     */
    private void openEnderChest(ServerPlayer player) {
        var chest = player.getEnderChestInventory();
        var opened = player.openMenu(new SimpleMenuProvider(
                (id, inventory, p) -> ChestMenu.threeRows(id, inventory, chest),
                Component.translatable("container.enderchest")));
        if (opened.isPresent()) {
            playSuccess(player);
        } else {
            sendFail(player, "末影箱没能打开，请稍后再试。");
        }
    }

    /**
     * 整活：领一个「免费」铁砧 —— 在头顶上方 {@value #ANVIL_HEIGHT} 格放一个铁砧方块，原版的重力会自己让它掉下来
     * （落到地上就是一个真的铁砧）。头顶那一段有一格挡着、或者落点高出世界顶，就「投递不可达」；冷却单独记
     * （{@code menu-anvil-cooldown}），成功那一刻才起算，退服不清。顺手给 1.5 秒缓慢 IV（不显示粒子与图标），
     * 罩住落下的大半程；最后一点时间特意留给玩家反应（见 {@link #ANVIL_SLOW_TICKS}）。
     */
    private void dropAnvil(ServerPlayer player) {
        long wait = anvilCooldownLeft(player);
        if (wait > 0) {
            sendFail(player, "铁砧还在路上，请 " + wait + " 秒后再来。");
            return;
        }
        try {
            if (!skyIsClear(player)) {
                sendFail(player, "投递服务不可达，请移动至开阔地带尝试。");
                return;
            }
            // 落点：头顶上方第 ANVIL_HEIGHT 格。放的是真的铁砧方块（flags 3 = 通知邻居 + 同步客户端），
            // 原版 FallingBlock.onPlace 会自己排一个计划刻让它掉下来，不用自己拼下落方块的 NBT
            BlockPos base = player.blockPosition();
            BlockPos top = new BlockPos(base.getX(), base.getY() + ANVIL_HEIGHT, base.getZ());
            player.level().setBlock(top, Blocks.ANVIL.defaultBlockState(), Block.UPDATE_ALL);
            player.addEffect(new MobEffectInstance(MobEffects.SLOWNESS, ANVIL_SLOW_TICKS, 3, false, false, false));
            lastAnvil.put(player.getUUID(), System.currentTimeMillis());
            player.sendSystemMessage(Component.literal("铁砧领取成功，注意查收。").withStyle(ChatFormatting.GREEN));
            playSuccess(player);
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("扔铁砧失败（{}）: {}", player.getScoreboardName(), e.getMessage());
            sendFail(player, "铁砧没能扔下来，请稍后再试。");
        }
    }

    /** 头顶上方 {@value #ANVIL_HEIGHT} 格是不是都能穿过去（空气、水、岩浆……），并且落点那一格得在世界顶之内。 */
    private static boolean skyIsClear(ServerPlayer player) {
        BlockPos base = player.blockPosition();
        if (player.level().isOutsideBuildHeight(base.above(ANVIL_HEIGHT))) {
            return false;    // 落点在世界顶之外，方块放不上去
        }
        for (int i = 1; i <= ANVIL_HEIGHT; i++) {    // 头那一格往上，连落点一共 ANVIL_HEIGHT 格
            BlockPos pos = base.above(i);
            if (!player.level().getBlockState(pos).getCollisionShape(player.level(), pos).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /** 还要等几秒才能再领（向上取整）；0 = 现在就能。冷却 0 或负数 = 不设冷却。 */
    private long anvilCooldownLeft(ServerPlayer player) {
        if (cfg.anvilCooldownSec <= 0) {
            return 0L;
        }
        Long last = lastAnvil.get(player.getUUID());
        if (last == null) {
            return 0L;
        }
        long left = cfg.anvilCooldownSec * 1000L - (System.currentTimeMillis() - last);
        return left <= 0 ? 0L : (left + 999) / 1000;
    }

    private boolean welfareEnabled(Welfare w) {
        return switch (w) {
            case FOOD -> cfg.foodEnable;
            case BOW -> cfg.bowEnable;
            case ARROW -> cfg.arrowEnable;
            case WEAPON -> cfg.weaponEnable;
        };
    }

    private long welfareCooldownSec(Welfare w) {
        return switch (w) {
            case FOOD -> cfg.foodCooldownSec;
            case BOW -> cfg.bowCooldownSec;
            case ARROW -> cfg.arrowCooldownSec;
            case WEAPON -> cfg.weaponCooldownSec;
        };
    }

    /**
     * 领一份免费福利：先看自己的冷却，再把东西放进背包（满了掉在脚边）；成功那一刻才记冷却，退服不清。
     * 发的是什么这里不写 —— 玩家领到自己看。
     */
    private void giveWelfare(ServerPlayer player, Welfare w) {
        long wait = welfareCooldownLeft(player, w);
        if (wait > 0) {
            sendFail(player, w.label + " 刚领过，请 " + wait + " 秒后再来。");
            return;
        }
        try {
            boolean full = false;
            for (ItemStack stack : welfareStacks(player, w)) {
                if (player.getInventory().add(stack)) {
                    continue;
                }
                full = true;
                // 背包放不下的掉在脚边 —— 与 /give 的行为一致，不算失败
                var drop = player.createItemStackToDrop(stack, true, false);
                if (drop != null) {
                    player.level().addFreshEntity(drop);
                }
            }
            lastWelfare.computeIfAbsent(w, k -> new ConcurrentHashMap<>())
                    .put(player.getUUID(), System.currentTimeMillis());
            player.sendSystemMessage(Component.literal(full ? "背包满了，掉在了脚边，注意查收。" : "领取成功，注意查收。")
                    .withStyle(ChatFormatting.GREEN));
            playSuccess(player);
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("发放福利失败（{}）: {}", player.getScoreboardName(), e.getMessage());
            sendFail(player, "没能发放，请稍后再试。");
        }
    }

    /** 还要等几秒才能再领这份福利（向上取整）；0 = 现在就能。冷却 0 或负数 = 不设冷却。 */
    private long welfareCooldownLeft(ServerPlayer player, Welfare w) {
        long cooldown = welfareCooldownSec(w);
        if (cooldown <= 0) {
            return 0L;
        }
        Map<UUID, Long> last = lastWelfare.get(w);
        Long at = last == null ? null : last.get(player.getUUID());
        if (at == null) {
            return 0L;
        }
        long left = cooldown * 1000L - (System.currentTimeMillis() - at);
        return left <= 0 ? 0L : (left + 999) / 1000;
    }

    /**
     * 一份福利里有哪几样：用户给的 give 指令原文（{@link Give}），交给 /give 自己用的那个解析器 —— 和手敲指令发出来的
     * 一模一样。解析不了会抛 CommandSyntaxException，由 giveWelfare 统一说「没能发放」。
     */
    private static List<ItemStack> welfareStacks(ServerPlayer player, Welfare w) throws CommandSyntaxException {
        List<ItemStack> out = new ArrayList<>();
        ItemParser parser = new ItemParser(player.level().registryAccess());
        for (Give g : w.gives) {
            out.add(parser.parse(new StringReader(g.item().strip())).createItemStack(g.count()));
        }
        return out;
    }

    /** 重生点 = 死了会复活的地方：所在维度、坐标、朝向，以及是不是世界出生点。 */
    private record RespawnSpot(ServerLevel level, BlockPos pos, float yaw, boolean worldSpawn) {
    }

    /**
     * 设过床 / 重生锚就是那儿；没设过就是主世界的世界出生点（原版重生也是这样）。所在维度没加载就当不可用（null）。
     */
    private RespawnSpot respawnTarget(ServerPlayer player) {
        ServerPlayer.RespawnConfig config = player.getRespawnConfig();
        if (config != null) {
            ServerLevel level = server.getLevel(config.respawnData().dimension());
            return level == null ? null
                    : new RespawnSpot(level, config.respawnData().pos(), config.respawnData().yaw(), false);
        }
        ServerLevel overworld = server.overworld();
        var spawn = overworld.getRespawnData();
        return new RespawnSpot(overworld, spawn.pos(), spawn.yaw(), true);
    }

    /** 「传送重生点」的悬停：重生点的维度与坐标；没设过床 / 重生锚就写明是世界出生点。 */
    private Component respawnHover(ServerPlayer player) {
        if (player.getRespawnConfig() == null) {
            return Component.literal("未设置床或重生锚，将传送到世界出生点");
        }
        RespawnSpot spot = respawnTarget(player);
        if (spot == null) {
            return Component.literal("传送到重生点（所在世界已不可用）");
        }
        return Component.literal("传送到重生点：" + spot.level().dimension().identifier() + " "
                + spot.pos().getX() + " " + spot.pos().getY() + " " + spot.pos().getZ());
    }

    /** 传送到重生点（死了会复活的地方）。与另两个传送一样过共用冷却、成功才全服播报。 */
    private void teleportToRespawn(ServerPlayer player) {
        RespawnSpot spot = respawnTarget(player);
        if (spot == null) {
            sendFail(player, "重生点所在世界已不可用。");
            return;
        }
        if (!cooldownOk(player)) {
            sendFail(player, "传送太频繁，请稍候。");
            return;
        }
        var ok = player.teleportTo(spot.level(), spot.pos().getX() + 0.5, spot.pos().getY(), spot.pos().getZ() + 0.5,
                java.util.Set.of(), spot.yaw(), player.getXRot(), true);
        if (ok) {
            server.getPlayerList().broadcastSystemMessage(Component.literal("")
                    .append(styled(player.getScoreboardName(), 0x55FFFF, false))
                    .append(styled(" 已传送到重生点", 0xFFFF55, false)), false);
            playSuccess(player);
        } else {
            teleportFailed(player);
        }
    }

    /** 没办成的提示：一句话（红色）+ 失败音。取消赠送、隐藏 / 公开好感这类中性操作不走这里。 */
    private void sendFail(ServerPlayer player, String text) {
        sendFail(player, Component.literal(text).withStyle(ChatFormatting.RED));
    }

    /** 同上，颜色由调用方定（「你手上没有东西」原来是灰色，照旧）。 */
    private void sendFail(ServerPlayer player, Component line) {
        playFail(player);
        player.sendSystemMessage(line);
    }

    /** 点按钮 / 办成了 / 没办成的音效（配置里填空的不响）。点按钮的那一声在 ActionFlow.onClick 里放。 */
    void playClick(ServerPlayer player) {
        playSound(player, cfg.clickSound);
    }

    void playSuccess(ServerPlayer player) {
        playSound(player, cfg.successSound);
    }

    void playFail(ServerPlayer player) {
        playSound(player, cfg.failSound);
    }

    private static void playSound(ServerPlayer player, SoundEvent sound) {
        if (sound != null) {
            // 只发给这一个玩家（原版 /playsound 指定单人时的写法）。不能用 Player.playSound：
            // 那个是放给周围所有人的，自己反而听不到（它把自己当成了「排除对象」）
            player.connection.send(new ClientboundSoundPacket(BuiltInRegistries.SOUND_EVENT.wrapAsHolder(sound),
                    SoundSource.PLAYERS, player.getX(), player.getY(), player.getZ(), 1.0f, 1.0f,
                    player.getRandom().nextLong()));
        }
    }

    // ------------------------------------------------------------------
    // G 键菜单（2026-12-30，第二十三轮）：根菜单是数据文件里的静态对话框（data/netherlink/dialog/menu.json，
    // 加在 #minecraft:quick_actions 标签里，按 G 直接弹），这里按玩家现开各页
    // ------------------------------------------------------------------

    /** 传送请求的有效期：和组队邀请（TeamData.INVITE_TTL_MS）同一个数。只记在内存里，重启清空。 */
    private static final long TP_REQUEST_TTL_MS = 60_000L;

    // 弹窗菜单的文案（三端逐字相同，另两端是同名常量）
    static final String D_TELEPORT = "传送";
    static final String D_TOOLS = "功能";
    static final String D_WELFARE = "福利";
    static final String D_KARMA = "我的好感";
    static final String D_TPAHERE = "将其他玩家传送过来";
    static final String D_BACK = "返回";
    static final String D_EXIT = "退出";
    static final String H_D_BACK_ROOT = "回到根菜单";
    static final String H_D_BACK = "回到上一页";
    static final String H_D_EXIT = "关闭菜单，回到游戏";
    static final String H_D_TP_PLAYER = "选一个在线玩家，向 TA 发送请求，TA 同意后你传送过去 · 60 秒内有效";
    static final String H_D_TPAHERE = "选一个在线玩家，向 TA 发送请求，TA 同意后传送过来 · 60 秒内有效";
    static final String H_D_DEATH = "回到上次死亡的地方";
    static final String H_D_RESPAWN = "回到自己的重生点";
    static final String H_D_GIFT_YES = "东西立刻给对方，自己手上就没了";
    static final String D_NO_WELFARE = "当前没有可以领取的福利。";
    static final String MENU_CLOSED = "菜单已关闭。";
    static final String TP_TPA_SENT = "发送传送请求，对方同意后你会传送过去。";
    static final String TP_TPAHERE_SENT = "发送请求，对方同意后会传送过来。";
    static final String TP_TPA_ASK = " 想传送到你身边";
    static final String TP_TPAHERE_ASK = " 想把你传送过去";
    static final String TP_TPA_YES = " 会传送到你身边";
    static final String TP_TPAHERE_YES = "你会传送到 ";
    static final String TP_TPAHERE_YES_TAIL = " 身边";
    static final String TP_NO = "不会传送";
    static final String TP_YES = "同意";
    static final String TP_DECLINE = "拒绝";
    static final String TP_EXPIRED = "这个请求已经过期。";
    static final String TP_DECLINED = "已拒绝。";
    static final String TP_DECLINE_NOTICE = " 拒绝了你的传送请求。";
    static final String TP_ACCEPTED = "已同意。";
    static final String TP_ACCEPT_NOTICE = " 同意了你的请求。";
    static final String TP_PICK_GIFT = "把手上的东西送给 ";
    static final String TP_PICK_HERE = "请 ";
    static final String TP_PICK_HERE_TAIL = " 传送过来";
    static final String TP_PICK_TPA = "向 ";
    static final String TP_PICK_TPA_TAIL = " 发送请求";

    /** 玩家列表页是干什么用的：传送到对方身边 / 请对方过来 / 赠送手上的物品。前两种要对方同意。 */
    enum ListMode { TPA, TPAHERE, GIFT }

    /** 一条传送请求：谁（UUID + 发请求时的名字）、哪一种、什么时候发的。 */
    private record TpRequest(UUID from, String fromName, ListMode mode, long at) { }

    /** 请求者 UUID →（目标 UUID → 请求）。只在服务端主线程访问。 */
    private final Map<UUID, Map<UUID, TpRequest>> tpRequests = new HashMap<>();

    /** 根对话框的注册名（数据文件 data/netherlink/dialog/menu.json）：弹窗页的「返回」靠 show_dialog 跳回去。 */
    private static final ResourceKey<Dialog> ROOT_KEY =
            ResourceKey.create(Registries.DIALOG, Identifier.fromNamespaceAndPath("netherlink", "menu"));

    /** 根菜单点了哪个入口（ActionFlow 转来，已在主线程）：按玩家现开那一页。菜单关着就只说一句。 */
    void openDialogPage(ServerPlayer player, String page) {
        if (!cfg.enable) {
            player.sendSystemMessage(styled(MENU_CLOSED, 0xAAAAAA, false));
            return;
        }
        playClick(player);
        switch (page) {
            case "teleport" -> showTeleportPage(player);
            case "team" -> {
                if (teamOpener != null) {
                    teamOpener.accept(player);   // 「组队」只是入口，点进去的全在 TeamFlow
                }
            }
            case "tools" -> showToolsPage(player);
            case "welfare" -> showWelfarePage(player);
            case "karma" -> showKarmaPage(player);
            default -> {
            }
        }
    }

    /** 「传送」页：传送到玩家 / 把别人拉过来 / 死亡点 / 重生点。 */
    private void showTeleportPage(ServerPlayer player) {
        List<ActionButton> actions = new ArrayList<>();
        actions.add(dialogButton(cfg.itemTeleportPlayer, 0x55FFFF, Component.literal(H_D_TP_PLAYER),
                () -> showDialogPlayerList(player, 1, ListMode.TPA)));
        actions.add(dialogButton(D_TPAHERE, 0x55FFFF, Component.literal(H_D_TPAHERE),
                () -> showDialogPlayerList(player, 1, ListMode.TPAHERE)));
        actions.add(dialogButton(cfg.itemTeleportDeath, 0xFF55FF, Component.literal(H_D_DEATH),
                () -> teleportToDeath(player)));
        actions.add(dialogButton(cfg.itemTeleportRespawn, 0x55FF55, Component.literal(H_D_RESPAWN),
                () -> teleportToRespawn(player)));
        player.openDialog(Holder.direct(dialogPage(styled(D_TELEPORT, 0x55FFFF, true), List.of(), actions, dialogBackRoot())));
    }

    /**
     * 弹窗的玩家列表（传送 / 拉人 / 赠送共用一页，用途由 mode 决定）：正文一行人数与页码，
     * 玩家按钮两列（名字 + 好感后缀），翻页按钮排在最后，底部「返回」回上一页。
     */
    private void showDialogPlayerList(ServerPlayer player, int page, ListMode mode) {
        try {
            List<ServerPlayer> targets = menuTargets(player);
            int total = targets.size();
            int size = pageSize();
            int pages = pageCount(total, size);
            int current = Math.min(Math.max(1, page), pages);
            List<Component> body = new ArrayList<>();
            List<ActionButton> actions = new ArrayList<>();
            if (total == 0) {
                body.add(Component.literal("  当前没有其他在线玩家。").withStyle(ChatFormatting.GRAY));
            } else {
                StringBuilder info = new StringBuilder("  ");
                if (size != Integer.MAX_VALUE) {
                    info.append("第 ").append(current).append('/').append(pages).append(" 页 · ");
                }
                info.append("共 ").append(total).append(" 人在线");
                if (mode == ListMode.GIFT) {
                    ItemStack held = player.getInventory().getSelectedItem();
                    info.append(held.isEmpty() ? " · 你手上没有东西" : " · 将送出 " + itemText(held));
                }
                body.add(Component.literal(info.toString()).withStyle(ChatFormatting.GRAY));
                int from = (current - 1) * size;
                int to = (int) Math.min((long) total, (long) from + size);
                for (ServerPlayer target : targets.subList(from, to)) {
                    // 把目标名字捕获进闭包，不编码序号；执行时按名字重新查（与聊天版同一套）
                    final String name = target.getScoreboardName();
                    actions.add(dialogButton(Component.literal(name).withStyle(ChatFormatting.GREEN)
                                    .append(karmaSuffix(target)),
                            Component.literal(pickTooltip(mode, name)), () -> {
                                if (mode == ListMode.GIFT) {
                                    askGiftDialog(player, name, current);
                                } else {
                                    requestTeleport(player, name, mode);
                                }
                            }));
                }
                if (current > 1) {
                    actions.add(dialogButton("上一页", 0x55FFFF, Component.literal("看上一页"),
                            () -> showDialogPlayerList(player, current - 1, mode)));
                }
                if (current < pages) {
                    actions.add(dialogButton("下一页", 0x55FFFF, Component.literal("看下一页"),
                            () -> showDialogPlayerList(player, current + 1, mode)));
                }
            }
            ActionButton back = mode == ListMode.GIFT
                    ? dialogBack(() -> showToolsPage(player)) : dialogBack(() -> showTeleportPage(player));
            player.openDialog(Holder.direct(dialogPage(styled(listTitle(mode), 0x55FFFF, true), body, actions, back)));
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("发送弹窗玩家列表失败（{}）: {}", player.getScoreboardName(), e.toString());
        }
    }

    /** 玩家列表页的标题：按用途用配置里那个按钮名（「将其他玩家传送过来」没有配置键，文字固定）。 */
    private String listTitle(ListMode mode) {
        return switch (mode) {
            case GIFT -> cfg.itemGift;
            case TPAHERE -> D_TPAHERE;
            default -> cfg.itemTeleportPlayer;
        };
    }

    /** 玩家按钮的悬停：点下去会发生什么。 */
    private static String pickTooltip(ListMode mode, String name) {
        return switch (mode) {
            case GIFT -> TP_PICK_GIFT + name;
            case TPAHERE -> TP_PICK_HERE + name + TP_PICK_HERE_TAIL;
            default -> TP_PICK_TPA + name + TP_PICK_TPA_TAIL;
        };
    }

    /** 弹窗的赠送确认：正文写明把什么送给谁、中间画着那组东西；「返回」回赠送名单（ESC 同）。 */
    private void askGiftDialog(ServerPlayer player, String targetName, int page) {
        ServerPlayer target = server.getPlayerList().getPlayerByName(targetName);
        if (target == null) {
            sendFail(player, targetName + " 已不在线。");
            showDialogPlayerList(player, page, ListMode.GIFT);   // 名单变了，顺手重开一页
            return;
        }
        ItemStack held = player.getInventory().getSelectedItem();
        if (held.isEmpty()) {
            sendFail(player, "你手上没有东西。");
            return;
        }
        final ItemStack captured = held.copy();   // 点「确认赠送」时手上的必须还是它（giveHeldTo 里核）
        ItemStack shown = captured.copy();
        shown.setCount(Math.max(1, Math.min(captured.getCount(), 99)));
        ActionButton yes = dialogButton("确认赠送", 0xFFFF55, Component.literal(H_D_GIFT_YES),
                () -> giveHeldTo(player, targetName, captured));
        ActionButton back = dialogBack(() -> showDialogPlayerList(player, page, ListMode.GIFT));
        player.openDialog(Holder.direct(dialogConfirm(styled(cfg.itemGift, 0x55FFFF, true), List.of(
                new PlainMessage(styled("把 " + itemText(captured) + " 送给 " + targetName + "？", 0xAAAAAA, false),
                        PlainMessage.DEFAULT_WIDTH),
                new ItemBody(ItemStackTemplate.fromStack(shown), Optional.empty(), true, true, 64, 64)), yes, back)));
    }

    /** 「功能」页：末影箱 / 展示手上的物品 / 赠送手上的物品（按开关显示）。 */
    private void showToolsPage(ServerPlayer player) {
        List<ActionButton> actions = new ArrayList<>();
        if (cfg.enderChestEnable) {
            actions.add(dialogButton(cfg.itemEnderChest, 0xAA00AA, Component.literal("打开自己的末影箱"),
                    () -> openEnderChest(player)));
        }
        actions.add(dialogButton(cfg.itemShowItem, 0xFFFF55, Component.literal("把手上的物品展示给全服"),
                () -> showHeldItem(player)));
        if (cfg.giftEnable) {
            actions.add(dialogButton(cfg.itemGift, 0xFFFF55,
                    Component.literal("把手上的整组物品送给在线的玩家，对方不用确认"),
                    () -> showDialogPlayerList(player, 1, ListMode.GIFT)));
        }
        player.openDialog(Holder.direct(dialogPage(styled(D_TOOLS, 0xFFFF55, true), List.of(), actions, dialogBackRoot())));
    }

    /** 「福利」页：开了的免费福利 + 铁砧。按钮与悬停同聊天版（发的是什么不剧透）。 */
    private void showWelfarePage(ServerPlayer player) {
        List<ActionButton> actions = new ArrayList<>();
        for (Welfare w : Welfare.values()) {
            if (welfareEnabled(w)) {
                actions.add(dialogButton(w.label, 0x55FF55, Component.literal(w.hover), () -> giveWelfare(player, w)));
            }
        }
        if (cfg.anvilEnable) {
            actions.add(dialogButton(cfg.itemAnvil, 0x55FF55, Component.literal("点击派送铁砧"),
                    () -> dropAnvil(player)));
        }
        List<Component> body = actions.isEmpty()
                ? List.of(Component.literal("  " + D_NO_WELFARE).withStyle(ChatFormatting.GRAY)) : List.of();
        player.openDialog(Holder.direct(dialogPage(styled(D_WELFARE, 0x55FF55, true), body, actions, dialogBackRoot())));
    }

    /** 「我的好感」页：正文是聊天版那一行的数值，按钮是隐藏 / 公开开关；点一下重开本页。 */
    private void showKarmaPage(ServerPlayer player) {
        Integer karma = karmaOf.apply(player.getScoreboardName());
        boolean hidden = hiddenKarma.contains(player.getUUID());
        Component value = karma == null
                ? styled(connectedToAstrBot.getAsBoolean() ? "还没同步，连上 AstrBot 后会更新" : "未连接服务器无法查询", 0x555555, false)
                : styled(String.valueOf(karma), karmaColor(karma), false);
        Component line = styled("你的好感：", 0xAAAAAA, false).append(value);
        ActionButton toggle = dialogButton(hidden ? "公开我的好感" : "隐藏我的好感", 0xAAAAAA,
                Component.literal(hidden ? "点一下：别人在玩家列表里就能看到你的好感"
                        : "点一下：别人在玩家列表里就看不到你的好感"), () -> {
                    toggleKarmaHidden(player);
                    showKarmaPage(player);
                });
        player.openDialog(Holder.direct(dialogPage(styled(D_KARMA, 0xAAAAAA, true), List.of(line), List.of(toggle), dialogBackRoot())));
    }

    /**
     * 弹窗页：标题 + 正文几行 + 按钮两列（本页按钮，末尾红色「退出」）+ 底部白色「返回」（回上一级）。
     * 原版把 ESC 绑在底部那个按钮上（ButtonListDialog.onCancel 取 exit_action 的动作）：ESC = 返回。队伍菜单（TeamFlow）也用。
     */
    MultiActionDialog dialogPage(Component title, List<Component> body, List<ActionButton> actions, ActionButton back) {
        List<DialogBody> lines = new ArrayList<>();
        for (Component line : body) {
            lines.add(new PlainMessage(line, PlainMessage.DEFAULT_WIDTH));
        }
        return new MultiActionDialog(new CommonDialogData(title, Optional.empty(), true, false,
                DialogAction.CLOSE, lines, List.of()), withExit(actions), Optional.of(back), DIALOG_COLUMNS);
    }

    /** 本页按钮的后面补一个红色「退出」：不带动作，点了只关对话框、回到游戏（ESC 不走它，走底部的「返回」）。 */
    static List<ActionButton> withExit(List<ActionButton> actions) {
        List<ActionButton> grid = new ArrayList<>(actions);
        grid.add(dialogExit());
        return grid;
    }

    /** 弹窗按钮区末尾的「退出」（队伍菜单也用）：不带动作。 */
    static ActionButton dialogExit() {
        return new ActionButton(new CommonButtonData(styled(D_EXIT, 0xFF5555, false),
                Optional.of(Component.literal(H_D_EXIT)), CommonButtonData.DEFAULT_WIDTH), Optional.empty());
    }

    /**
     * 弹窗确认框：标题 + 正文 + 「确认」和红色「退出」两个按钮 + 底部白色「返回」（ESC = 返回）。
     * 原版的 confirmation 类型只有「是 / 否」两个按钮、放不进「退出」，所以用 multi_action。
     */
    MultiActionDialog dialogConfirm(Component title, List<DialogBody> body, ActionButton yes, ActionButton back) {
        return new MultiActionDialog(new CommonDialogData(title, Optional.empty(), true, false, DialogAction.CLOSE,
                body, List.of()), withExit(List.of(yes)), Optional.of(back), DIALOG_COLUMNS);
    }

    /** 弹窗按钮（队伍菜单也用）：经 netherlink:dialog 通道回到 ActionFlow（一次性 key、主线程）。 */
    ActionButton dialogButton(String label, int rgb, Component tooltip, Runnable action) {
        return dialogButton(styled(label, rgb, false), tooltip, action);
    }

    ActionButton dialogButton(Component label, Component tooltip, Runnable action) {
        CompoundTag additions = new CompoundTag();
        additions.putString("k", actions.registerDialogAction((p, tag) -> action.run()));
        return new ActionButton(new CommonButtonData(label, Optional.of(tooltip), CommonButtonData.DEFAULT_WIDTH),
                Optional.of(new CustomAll(ActionFlow.CLICK_DIALOG, Optional.of(additions))));
    }

    /** 弹窗按钮（拿得到点的人的版本，队伍确认页的「取消」用）：回调里带点击的玩家。 */
    ActionButton dialogButtonFor(String label, int rgb, Component tooltip, Consumer<ServerPlayer> action) {
        CompoundTag additions = new CompoundTag();
        additions.putString("k", actions.registerDialogAction((p, tag) -> action.accept(p)));
        return new ActionButton(new CommonButtonData(styled(label, rgb, false), Optional.of(tooltip),
                CommonButtonData.DEFAULT_WIDTH), Optional.of(new CustomAll(ActionFlow.CLICK_DIALOG, Optional.of(additions))));
    }

    /** 弹窗底部「返回」：上一页是按玩家现开的，回服务端重开。 */
    ActionButton dialogBack(Runnable back) {
        return dialogBack(H_D_BACK, back);
    }

    /** 弹窗底部「返回」，悬停说明回哪一页（队伍菜单用）。 */
    ActionButton dialogBack(String hover, Runnable back) {
        return dialogButton(D_BACK, 0xFFFFFF, Component.literal(hover), back);
    }

    /** 弹窗底部「返回」到根菜单：根菜单是注册过的静态对话框，客户端本地跳转（show_dialog），不过服务端。 */
    ActionButton dialogBackRoot() {
        Holder<Dialog> root = server.registryAccess().lookupOrThrow(Registries.DIALOG).get(ROOT_KEY)
                .orElseThrow(() -> new IllegalStateException("netherlink:menu dialog not registered (data file missing from jar?)"));
        return new ActionButton(new CommonButtonData(styled(D_BACK, 0xFFFFFF, false),
                Optional.of(Component.literal(H_D_BACK_ROOT)), CommonButtonData.DEFAULT_WIDTH),
                Optional.of(new StaticAction(new ClickEvent.ShowDialog(root))));
    }

    /**
     * 发传送请求（聊天菜单的「传送到玩家」和弹窗菜单共用）：记下、告诉双方；对方在聊天里点「同意」才真的传。
     * 同一对人再发一次就刷新计时，过期的顺手清。冷却在这里查（发请求就算一次动作）。
     * 返回 false = 对方已不在线（调用方决定要不要重开名单）。
     */
    private boolean requestTeleport(ServerPlayer player, String targetName, ListMode mode) {
        ServerPlayer target = server.getPlayerList().getPlayerByName(targetName);
        if (target == null) {
            sendFail(player, targetName + " 已不在线。");
            return false;
        }
        if (target.getUUID().equals(player.getUUID())) {
            return true;
        }
        if (!cooldownOk(player)) {
            sendFail(player, "传送太频繁，请稍候。");
            return true;
        }
        sweepTpRequests();
        tpRequests.computeIfAbsent(player.getUUID(), k -> new HashMap<>())
                .put(target.getUUID(), new TpRequest(player.getUUID(), player.getScoreboardName(), mode,
                        System.currentTimeMillis()));
        player.sendSystemMessage(styled("已向 " + targetName + " "
                + (mode == ListMode.TPA ? TP_TPA_SENT : TP_TPAHERE_SENT), 0xAAAAAA, false));
        final UUID fromId = player.getUUID();
        final String from = player.getScoreboardName();
        target.sendSystemMessage(styled(from, 0x55FF55, false)
                .append(Component.literal(mode == ListMode.TPA ? TP_TPA_ASK : TP_TPAHERE_ASK).withStyle(ChatFormatting.GRAY)));
        target.sendSystemMessage(Component.literal(" ")
                .append(menuButton(TP_YES, 0x55FF55, Component.literal(mode == ListMode.TPA
                        ? from + TP_TPA_YES : TP_TPAHERE_YES + from + TP_TPAHERE_YES_TAIL),
                        () -> answerTeleport(target, fromId, true)))
                .append(Component.literal("  "))
                .append(menuButton(TP_DECLINE, 0xAAAAAA, Component.literal(TP_NO),
                        () -> answerTeleport(target, fromId, false))));
        return true;
    }

    /** 对方点了「同意 / 拒绝」（聊天按钮，闭包里带着请求者 UUID）。 */
    private void answerTeleport(ServerPlayer target, UUID fromId, boolean accept) {
        sweepTpRequests();
        Map<UUID, TpRequest> mine = tpRequests.get(fromId);
        TpRequest req = mine == null ? null : mine.remove(target.getUUID());
        if (req == null) {
            sendFail(target, TP_EXPIRED);
            return;
        }
        ServerPlayer from = server.getPlayerList().getPlayer(fromId);
        if (!accept) {
            target.sendSystemMessage(styled(TP_DECLINED, 0xAAAAAA, false));
            if (from != null) {
                from.sendSystemMessage(styled(target.getScoreboardName() + TP_DECLINE_NOTICE, 0xAAAAAA, false));
            }
            return;
        }
        if (from == null) {
            sendFail(target, req.fromName() + " 已不在线。");
            return;
        }
        ServerPlayer mover = req.mode() == ListMode.TPA ? from : target;
        ServerPlayer dest = req.mode() == ListMode.TPA ? target : from;
        target.sendSystemMessage(styled(TP_ACCEPTED, 0x55FF55, false));
        from.sendSystemMessage(styled(target.getScoreboardName() + TP_ACCEPT_NOTICE, 0x55FF55, false));
        teleportPlayerTo(mover, dest);
    }

    /** 真的把 mover 传到 dest 身边（对方同意之后）：成功才播报，失败退冷却。 */
    private void teleportPlayerTo(ServerPlayer mover, ServerPlayer dest) {
        var ok = mover.teleportTo(dest.level(), dest.getX(), dest.getY(),
                dest.getZ(), java.util.Set.of(), dest.getYRot(), dest.getXRot(), true);
        if (ok) {
            announceTeleport(mover, dest.getScoreboardName());
            playSuccess(mover);
        } else {
            teleportFailed(mover);
        }
    }

    /** 清掉过期的传送请求（对方一直没点的那些）。 */
    private void sweepTpRequests() {
        long now = System.currentTimeMillis();
        tpRequests.values().forEach(m -> m.values().removeIf(r -> now - r.at() > TP_REQUEST_TTL_MS));
        tpRequests.values().removeIf(Map::isEmpty);
    }

    /** 玩家退出时清冷却记录和传送请求（Paper 端 onQuit 同款）。 */
    void onQuit(ServerPlayer player) {
        lastAction.remove(player.getUUID());
        tpRequests.remove(player.getUUID());
    }
}

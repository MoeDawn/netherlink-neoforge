package dev.eyf.netherlink.neoforge;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.ChatFormatting;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;

/**
 * 动作层：{@code action_offer} 确认卡渲染 + steps 执行 + 点击回调分发。
 *
 * <p>与 Paper 端（{@code netherlink-plugin} 的 handleActionOffer / sendConfirmCard /
 * runSteps / applyStep / countItem / takeItems …）逐条对应，协议相同：
 * <ul>
 *   <li>入帧 {@code action_offer{token, player, card, steps}} → 存 steps → 私聊卡片</li>
 *   <li>玩家点「确认/取消」→ {@link #onClick}（由 NeoForge 的 CustomClickActionEvent 转来）→
 *       runSteps → 出帧 {@code action_result{token, player, ok, detail}}</li>
 * </ul>
 *
 * <p>🔴 点击回调走原版 26.3 的 {@link ClickEvent.Custom}（客户端发
 * {@code ServerboundCustomClickActionPacket} 回服务端）；NeoForge 有现成的
 * {@code CustomClickActionEvent}（带 player、可取消）—— **不用计分板也不用 mixin**，
 * 与 Paper 的 {@code ClickEvent.callback} 同体验。
 *
 * <p>🔴 steps 语义与 Paper 端一致：
 * <ol>
 *   <li>所有 check 先干跑，任一不过整体中止（一个都不动）</li>
 *   <li>按类型扣之前查歧义（同种物品散落多格 → 列出格位拒绝）</li>
 *   <li>modify 是**合并**（{@link ItemTool#buildMergedItem}），没点名的组件保留</li>
 *   <li>附魔的增删（步骤上的 {@code enchant_add} / {@code enchant_remove}）在真物品上合并，
 *       同名覆盖（{@link #applyEnchants}）</li>
 * </ol>
 */
public final class ActionFlow {

    /** 点击回调的 id 前缀（token 编进 payload）。 */
    static final Identifier CLICK_CONFIRM = Identifier.fromNamespaceAndPath("netherlink", "confirm");
    static final Identifier CLICK_CANCEL = Identifier.fromNamespaceAndPath("netherlink", "cancel");
    static final Identifier CLICK_MENU = Identifier.fromNamespaceAndPath("netherlink", "menu");
    /** 对话框按钮的通道（组队用，见 TeamFlow）：payload 里带 k，与菜单按钮同一套一次性 key。 */
    static final Identifier CLICK_DIALOG = Identifier.fromNamespaceAndPath("netherlink", "dialog");

    /**
     * 一个待确认的动作：steps 原文 + **发卡时**读到的槽位快照。
     *
     * <p>🔴 快照里的 ItemStack 必须 `copy()`：`readSlot` 返回的是玩家背包里
     * 那个 ItemStack 的引用，玩家一改物品，引用内容会跟着变 —— 快照就失去
     * 意义了。点击时用快照与当前物品比对，防止「发卡后换货再确认」。
     */
    private static final class Pending {
        final String steps;
        final Map<String, ItemStack> snapshot;
        /** epoch millis；过期后点击一律拒绝，并由 `pruneExpiredPending` 清出内存。 */
        final long deadline;

        Pending(String steps, Map<String, ItemStack> snapshot, long deadline) {
            this.steps = steps;
            this.snapshot = snapshot;
            this.deadline = deadline;
        }
    }

    /**
     * 待确认的卡片：token → Pending。
     *
     * <p>🔴 必须并发安全：发卡与点击都在主线程，`pruneExpiredPending` 在发卡前
     * 顺手懒清理；仍用 ConcurrentHashMap，与 Paper 端同口径。
     */
    private final Map<Integer, Pending> pendingActions = new ConcurrentHashMap<>();

    /**
     * 最近进入执行路径的 token → 时间戳（epoch millis）。
     *
     * <p>只用于区分「已经处理过」与「过期被清理」两种点不到条目的情况；
     * 5 分钟后由 `pruneExpiredPending` 清掉（连点窗口远小于它）。
     */
    private final Map<Integer, Long> usedActions = new ConcurrentHashMap<>();

    /**
     * 菜单点击的 payload → 动作（本地菜单用，见 MenuFlow）。
     * 登记时记下时间，过期没人点的由 {@link #sweepMenuActions} 清掉。
     */
    private record MenuAction(Runnable action, long createdAt) {
    }

    /** 对话框按钮的回调（组队的创建 / 改名字 / 改颜色，见 TeamFlow）：payload 里的 k → 动作。 */
    private record DialogAction(java.util.function.BiConsumer<ServerPlayer, net.minecraft.nbt.CompoundTag> action,
                                long createdAt) {
    }

    /** 菜单按钮点了还能生效多久（毫秒）。与 Paper 端点击回调的 lifetime（1 小时）一致。 */
    private static final long MENU_ACTION_LIFETIME_MS = 60L * 60L * 1000L;
    /** 两次清理之间至少隔多久（毫秒）。登记在主线程、每渲染一个按钮一次，不能每次都全表扫。 */
    private static final long MENU_SWEEP_INTERVAL_MS = 60L * 1000L;

    private final Map<String, MenuAction> menuActions = new ConcurrentHashMap<>();
    /** 下一次可以扫过期动作的时刻（epoch millis）。 */
    private volatile long nextMenuSweep;

    private final Map<String, DialogAction> dialogActions = new ConcurrentHashMap<>();

    /** 本地菜单的按钮被点了一下（key 有效、还在寿命内），或 AstrBot 确认卡的「确认」「取消」被点了一下：
     * 主类接上 MenuFlow 的点击音；没接就不响。 */
    private java.util.function.Consumer<ServerPlayer> menuClickSound = p -> {
    };
    /** AstrBot 确认卡这一路办成了 / 没办成的音效（也是 MenuFlow 的）。主类接上，没接就不响。 */
    private java.util.function.Consumer<ServerPlayer> successSound = p -> {
    };
    private java.util.function.Consumer<ServerPlayer> failSound = p -> {
    };
    /** G 键根菜单（静态对话框）上的按钮点了 → 按玩家现开那一页（MenuFlow）。主类接上，没接就什么都不开。 */
    private java.util.function.BiConsumer<ServerPlayer, String> dialogPages = (p, page) -> {
    };

    private final MinecraftServer server;
    private final ItemTool items;

    ActionFlow(MinecraftServer server, ItemTool items) {
        this.server = server;
        this.items = items;
    }

    /** 接上本地菜单的点击音（MenuFlow 的 playClick）。菜单和队伍菜单的按钮都走 CLICK_MENU，所以在这里放。 */
    void setMenuClickSound(java.util.function.Consumer<ServerPlayer> sound) {
        this.menuClickSound = sound;
    }

    /** 接上 G 键根菜单的页面入口（MenuFlow 的 openDialogPage）。根菜单按钮的 id 是 netherlink:menu_<页名>。 */
    void setDialogPages(java.util.function.BiConsumer<ServerPlayer, String> opener) {
        this.dialogPages = opener;
    }

    /** 接上确认卡的结果音效（MenuFlow 的 playSuccess / playFail）。点按钮的那一声用 {@link #setMenuClickSound}。 */
    void setResultSounds(java.util.function.Consumer<ServerPlayer> success,
                         java.util.function.Consumer<ServerPlayer> fail) {
        this.successSound = success;
        this.failSound = fail;
    }

    // ------------------------------------------------------------------
    // 点击回调入口（CustomClickActionEvent 转来，已在服务端线程）
    // ------------------------------------------------------------------

    /**
     * 玩家点了带 {@link ClickEvent.Custom} 的聊天消息。
     *
     * @return true = 我们认这个 id（mixin 就不再走原版逻辑）
     */
    public boolean onClick(ServerPlayer player, Identifier id,
                           java.util.Optional<net.minecraft.nbt.Tag> payload) {
        net.minecraft.nbt.CompoundTag tag = payload.orElse(null)
                instanceof net.minecraft.nbt.CompoundTag ct ? ct : null;
        if (CLICK_CONFIRM.equals(id)) {
            menuClickSound.accept(player);      // 点了就先响一声；办没办成在 executePending 里另外响
            int token = tag != null && tag.contains("t") ? tag.getIntOr("t", 0) : 0;
            if (token != 0) {
                runSteps(player, token);
            }
            return true;
        }
        if (CLICK_CANCEL.equals(id)) {
            menuClickSound.accept(player);      // 取消是中性操作：只有这一声
            int token = tag != null && tag.contains("t") ? tag.getIntOr("t", 0) : 0;
            Pending removed = token == 0 ? null : pendingActions.remove(token);
            if (removed != null) {
                player.sendSystemMessage(Component.literal("已取消。")
                        .withStyle(ChatFormatting.GRAY));
                reportActionResult(token, player.getScoreboardName(), false, "玩家取消");
            }
            return true;
        }
        if (CLICK_MENU.equals(id)) {
            String key = tag != null && tag.contains("k") ? tag.getStringOr("k", "") : "";
            MenuAction act = menuActions.remove(key);
            // 过了寿命的按钮点了也不算（只是还没被清理扫到）；Paper 端的回调到点同样失效
            if (act != null && System.currentTimeMillis() - act.createdAt() <= MENU_ACTION_LIFETIME_MS) {
                menuClickSound.accept(player);      // 点了就响一声；办没办成另外响（MenuFlow.sendFail / playSuccess）
                act.action().run();
            }
            return true;
        }
        if (CLICK_DIALOG.equals(id)) {
            String key = tag != null && tag.contains("k") ? tag.getStringOr("k", "") : "";
            DialogAction act = dialogActions.remove(key);
            // 对话框按钮同样一次性：点了就移除；过期的不算
            if (act != null && System.currentTimeMillis() - act.createdAt() <= MENU_ACTION_LIFETIME_MS) {
                menuClickSound.accept(player);      // 弹窗按钮点了也响一声（与聊天按钮、Paper 端一致）
                act.action().accept(player, tag == null ? new net.minecraft.nbt.CompoundTag() : tag);
            }
            return true;
        }
        if (id.getNamespace().equals("netherlink") && id.getPath().startsWith("menu_")) {
            // G 键根菜单（数据文件里的静态对话框）上的按钮：没有 payload，靠 id 分辨点了哪个入口
            dialogPages.accept(player, id.getPath().substring("menu_".length()));
            return true;
        }
        return false;
    }

    /** 菜单注册一次性点击动作（MenuFlow 用）。顺手清掉过期没人点的。 */
    String registerMenuAction(Runnable action) {
        sweepMenuActions();
        String key = UUID.randomUUID().toString();
        menuActions.put(key, new MenuAction(action, System.currentTimeMillis()));
        return key;
    }

    /** 对话框按钮登记一次性回调（TeamFlow 用）；过期规则与菜单按钮相同。 */
    String registerDialogAction(java.util.function.BiConsumer<ServerPlayer, net.minecraft.nbt.CompoundTag> action) {
        sweepMenuActions();
        String key = UUID.randomUUID().toString();
        dialogActions.put(key, new DialogAction(action, System.currentTimeMillis()));
        return key;
    }

    /**
     * 清掉过期没人点的菜单动作（每分钟最多扫一次）。
     *
     * <p>🔴 按钮每渲染一次就登记一条、点了才移除：只靠点击移除的话，没人点的永远留着，
     * 还抓着已经下线的玩家对象。
     */
    private void sweepMenuActions() {
        long now = System.currentTimeMillis();
        if (now < nextMenuSweep) {
            return;
        }
        nextMenuSweep = now + MENU_SWEEP_INTERVAL_MS;
        long oldest = now - MENU_ACTION_LIFETIME_MS;
        menuActions.entrySet().removeIf(e -> e.getValue().createdAt() < oldest);
        dialogActions.entrySet().removeIf(e -> e.getValue().createdAt() < oldest);
    }

    // ------------------------------------------------------------------
    // action_offer → 确认卡
    // ------------------------------------------------------------------

    void handleActionOffer(JsonObject data) {
        final int token = data.has("token") ? data.get("token").getAsInt() : 0;
        final String playerName = data.has("player") ? data.get("player").getAsString() : "";
        final JsonObject card = data.has("card") ? data.getAsJsonObject("card") : new JsonObject();
        final JsonArray steps = data.has("steps") ? data.getAsJsonArray("steps") : new JsonArray();
        if (token == 0 || playerName.isEmpty()) {
            NetherLinkNeoForge.LOGGER.warn("action_offer 缺 token 或 player，忽略");
            return;
        }
        // TTL 由 AstrBot 的 action_offer 携带（缺省 120 秒），与它自己的
        // `_pending_actions` 同口径。过期后点击一律拒绝 —— 否则 AstrBot
        // 已经认不出 token（不扣好感），MC 却照给东西 = 白嫖。
        long ttl = 120L;
        try {
            if (data.has("ttl_seconds")) {
                // AstrBot 的 TTL 是 float（JSON 里是 `120.0`）—— 必须按
                // double 读：Gson 对 `120.0` 调 getAsLong 会抛 NumberFormat。
                double sec = data.get("ttl_seconds").getAsDouble();
                if (Double.isFinite(sec)) {
                    // 上限 7 天：防止畸形大数把 deadline 算溢出
                    ttl = Math.max(1L, Math.min((long) Math.ceil(sec),
                            7L * 24L * 3600L));
                }
            }
        } catch (Exception e) {
            ttl = 120L;
        }
        // 少 1 秒：保证 MC 先过期，不留「AstrBot 已认不出 token、MC 还能执行」的窗口
        final long deadline = System.currentTimeMillis()
                + Math.max(1_000L, ttl * 1_000L - 1_000L);
        // 顺手清掉过期没人点的，别让队列无限涨
        pruneExpiredPending();
        NetherLinkNeoForge.INSTANCE.runOnMainThread(() -> {
            ServerPlayer p = server.getPlayerList().getPlayerByName(playerName);
            if (p == null) {
                reportActionResult(token, playerName, false, "玩家不在线");
                return;
            }
            // 发卡前的槽位快照（**必须在主线程读**），与即时执行共用 snapshotSlots
            pendingActions.put(token,
                    new Pending(steps.toString(), snapshotSlots(p, steps), deadline));
            sendConfirmCard(p, token, card);
        });
    }

    /** steps 里点名的槽位 → 此刻那一格的物品（克隆；空格存 null）。发卡与即时执行共用。 */
    private static Map<String, ItemStack> snapshotSlots(ServerPlayer p, JsonArray steps) {
        // 只存 steps 里点名的槽位：take（check / clear）与 keep（modify）。
        Map<String, ItemStack> snapshot = new LinkedHashMap<>();
        for (JsonElement se : steps) {
            JsonObject st = se.getAsJsonObject();
            if (!st.has("slot")) {
                continue;
            }
            String slot = st.get("slot").getAsString();
            if (snapshot.containsKey(slot)) {
                continue;
            }
            ItemStack it = ItemTool.readSlot(p, slot);
            // 🔴 copy：readSlot 给的是背包里那个实例的引用。
            // 🔴 空槽也存一条 null —— 否则复核遍历不到它，玩家在
            //    发卡后往空格里放东西就不会被判「已变动」。
            snapshot.put(slot, it.isEmpty() ? null : it.copy());
        }
        return snapshot;
    }

    /**
     * 即时执行（AstrBot 的 `action_run{token, player, steps, ttl_seconds}`）：送礼收下时用。
     *
     * <p>与玩家点确认走**同一条**执行路径（{@link #executePending}）：复核、预校验、歧义检查
     * 一个不少，只是不发卡、不私聊玩家。任何一步没过都如实回报，AstrBot 那边不动好感、不播报。
     */
    void handleActionRun(JsonObject data) {
        final int token = data.has("token") ? data.get("token").getAsInt() : 0;
        final String playerName = data.has("player") ? data.get("player").getAsString() : "";
        final JsonArray steps = data.has("steps") ? data.getAsJsonArray("steps") : new JsonArray();
        if (token == 0 || playerName.isEmpty()) {
            NetherLinkNeoForge.LOGGER.warn("action_run 缺 token 或 player，忽略");
            return;
        }
        long ttl = 8L;
        try {
            if (data.has("ttl_seconds")) {
                // AstrBot 的 TTL 是 float（JSON 里是 `8.0`）—— 按 double 读
                double sec = data.get("ttl_seconds").getAsDouble();
                if (Double.isFinite(sec)) {
                    ttl = Math.max(1L, Math.min((long) Math.ceil(sec), 60L));
                }
            }
        } catch (Exception e) {
            ttl = 8L;
        }
        // 没有「MC 先过期」的余地：玩家点不了任何东西，不留那个窗口
        final long deadline = System.currentTimeMillis() + ttl * 1_000L;
        NetherLinkNeoForge.INSTANCE.runOnMainThread(() -> {
            ServerPlayer p = server.getPlayerList().getPlayerByName(playerName);
            if (p == null) {
                reportActionResult(token, playerName, false, "玩家不在线");
                return;
            }
            try {
                // 快照现在读：从 AstrBot 挑槽位到执行之间，玩家可能动过背包
                executePending(p, new Pending(steps.toString(), snapshotSlots(p, steps), deadline),
                        token, true);
            } catch (Throwable t) {
                NetherLinkNeoForge.LOGGER.warn("处理 action_run 失败（{{}}）: {{}}", playerName, t.toString());
                reportActionResult(token, playerName, false, "执行异常："
                        + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
            }
        });
    }

    /**
     * 整包清单（AstrBot 的 `inventory{id, player}` → `inventory_result`）：所有非空槽位，
     * 每格报「是什么、几个、叫什么、是不是普通的」。挑槽位在 AstrBot 那边做，
     * 本端只如实报。**只读**。
     *
     * <p>`name` 只报改过的名字（custom_name）：没改名的留空，AstrBot 那边按 ID 兜底、
     * 显示时用 MC 自己的本地化名。`plain` = 组件补丁是空的（没改名、附魔、属性、说明…）。
     * `components` 在原版这边始终是空串（见 {@link #componentsSnbt}）。
     */
    void handleInventory(JsonObject data) {
        final String id = data.has("id") ? data.get("id").getAsString() : "";
        final String playerName = data.has("player") ? data.get("player").getAsString() : "";
        NetherLinkNeoForge.INSTANCE.runOnMainThread(() -> {
            JsonObject out = new JsonObject();
            out.addProperty("type", "inventory_result");
            out.addProperty("id", id);
            JsonArray list = new JsonArray();
            out.add("items", list);
            try {
                ServerPlayer p = server.getPlayerList().getPlayerByName(playerName);
                out.addProperty("online", p != null);
                if (p != null) {
                    for (String slot : ItemTool.listingSlots(p)) {
                        ItemStack it = ItemTool.readSlot(p, slot);
                        if (it.isEmpty()) {
                            continue;
                        }
                        JsonObject e = new JsonObject();
                        e.addProperty("slot", slot);
                        e.addProperty("id", ItemTool.itemId(it));
                        e.addProperty("count", it.getCount());
                        e.addProperty("name", customName(it));
                        e.addProperty("plain", it.getComponentsPatch().isEmpty());
                        e.addProperty("components", componentsSnbt(it));
                        list.add(e);
                    }
                }
            } catch (Throwable t) {
                NetherLinkNeoForge.LOGGER.warn("处理 inventory 失败（{{}}）: {{}}", playerName, t.toString());
                out.addProperty("error", "读背包失败："
                        + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
            }
            report(out);
        });
    }

    /** 物品改过的名字（custom_name）；没改过返回空串。 */
    private static String customName(ItemStack it) {
        return it.has(net.minecraft.core.component.DataComponents.CUSTOM_NAME)
                ? ItemTool.plain(it.get(net.minecraft.core.component.DataComponents.CUSTOM_NAME)) : "";
    }

    /**
     * 丢掉已过期、没人点的 Pending。
     *
     * <p>本端没有 Bukkit 的全局定时调度器，改为在 `handleActionOffer` 发新卡前
     * 顺手懒清理（任何一次动作都先有一次 offer，实际不会积压）。点击时的拒绝
     * 由 `runSteps` 单独查 deadline，两者缺一不可。
     */
    private void pruneExpiredPending() {
        long now = System.currentTimeMillis();
        pendingActions.entrySet().removeIf(e -> now > e.getValue().deadline);
        // 已处理 token 只留 5 分钟：连点窗口远小于它，再久也没人会点
        usedActions.entrySet().removeIf(e -> now - e.getValue() > 5L * 60L * 1000L);
    }

    /**
     * 发卡前的快照：读槽位真实物品 + 试造物品。
     * 任一失败都如实回报，让 AstrBot 把原因回给 LLM（玩家还没看到卡）。
     *
     * <p>🔴 **整个读取循环在主线程**：`readSlot` / `buildItem` 都碰玩家背包与注册表。
     * 🔴 兜底必须包在**调度任务内部**：畸形请求（`slots:null`、条目缺 key）的异常
     *    发生在主线程任务里，`onWsMessage` 的 catch 接不住 —— 不自己回一条带
     *    error 的回执，AstrBot 只能干等超时。
     */
    void handleItemSnapshot(JsonObject data) {
        final String id = data.has("id") ? data.get("id").getAsString() : "";
        final String playerName = data.has("player") ? data.get("player").getAsString() : "";
        NetherLinkNeoForge.INSTANCE.runOnMainThread(() -> {
            JsonObject out;
            try {
                out = buildSnapshotResult(data, id, playerName);
            } catch (Throwable t) {
                NetherLinkNeoForge.LOGGER.warn("处理 item_snapshot 失败（{}）: {}",
                        playerName, t.toString());
                out = new JsonObject();
                out.addProperty("type", "item_snapshot_result");
                out.addProperty("id", id);
                out.addProperty("online", true);
                out.addProperty("error", "快照处理失败："
                        + (t.getMessage() == null
                           ? t.getClass().getSimpleName() : t.getMessage()));
                out.add("slots", new JsonArray());
                out.add("builds", new JsonArray());
            }
            report(out);
        });
    }

    /** 在主线程构造 `item_snapshot_result`；畸形数据抛出的异常由调度任务兜底。 */
    private JsonObject buildSnapshotResult(JsonObject data, String id, String playerName) {
        JsonObject out = new JsonObject();
        out.addProperty("type", "item_snapshot_result");
        out.addProperty("id", id);
        ServerPlayer p = server.getPlayerList().getPlayerByName(playerName);
        if (p == null) {
            out.addProperty("online", false);
            out.add("slots", new JsonArray());
            out.add("builds", new JsonArray());
            return out;
        }
        out.addProperty("online", true);
        JsonArray slots = new JsonArray();
        JsonArray reqSlots = data.has("slots")
                ? data.getAsJsonArray("slots") : new JsonArray();
        for (JsonElement se : reqSlots) {
            String slot = se.getAsJsonObject().get("slot").getAsString();
            JsonObject e = new JsonObject();
            e.addProperty("slot", slot);
            ItemStack it = ItemTool.readSlot(p, slot);
            boolean present = !it.isEmpty();
            e.addProperty("ok", present);
            if (!present) {
                e.addProperty("error", "那一格是空的");
            } else {
                e.addProperty("id", ItemTool.itemId(it));
                e.addProperty("count", it.getCount());
                e.addProperty("components", componentsSnbt(it));
            }
            slots.add(e);
        }
        out.add("slots", slots);
        JsonArray builds = new JsonArray();
        JsonArray reqBuilds = data.has("builds")
                ? data.getAsJsonArray("builds") : new JsonArray();
        for (JsonElement be : reqBuilds) {
            JsonObject b = be.getAsJsonObject();
            String key = b.get("key").getAsString();
            String comps = b.has("components") && !b.get("components").isJsonNull()
                    ? b.get("components").getAsString() : "";
            JsonObject e = new JsonObject();
            e.addProperty("key", key);
            String err;
            if (key.startsWith("merge:")) {
                String slot = key.substring(6);
                ItemStack cur = ItemTool.readSlot(p, slot);
                if (cur.isEmpty()) {
                    err = "那一格是空的：" + slot;
                } else {
                    // 原有的附魔随结果回报：AstrBot 据此算「新加了哪几级」、给卡片做悬停
                    //（它自己读不到原版端物品上的附魔）
                    e.add("before", ItemTool.enchantmentsJson(cur));
                    ItemStack merged = items.buildMergedItem(cur, comps);
                    String[] why = new String[1];
                    err = merged.isEmpty() ? "组件写法有问题，服务器造不出来"
                            : (applyEnchants(merged, b, why).isEmpty() ? why[0] : null);
                }
            } else {
                err = items.buildItem(b.get("id").getAsString(), 1, comps).isEmpty()
                      ? "物品写法有问题，服务器造不出来" : null;
            }
            e.addProperty("ok", err == null);
            if (err != null) {
                e.addProperty("error", err);
            }
            builds.add(e);
        }
        out.add("builds", builds);
        return out;
    }

    /**
     * 显式组件的 SNBT 串。
     *
     * <p>⚠️ 原版组件 API 与 Paper 的 DataComponentType 不是同一套：Paper 那边
     * 可以遍历 `getDataTypes()` 逐类型映射；原版这边要可靠地只序列化「显式写
     * 上去的」组件得走 registry-aware codec，且输出未必能直接回喂 `id[组件]`。
     * AstrBot 只把它当 **hint**，空串合法 —— 所以这里**始终返回空串**：快照
     * 本身（id / count / ok）仍然有效，只是卡片少一段提示。宁可少一段，也不
     * 拼半截/错误的组件串给 LLM 抄。
     */
    private static String componentsSnbt(ItemStack it) {
        return "";
    }

    /** 回报一条 JSON 到 AstrBot（快照回执用）。 */
    private void report(JsonObject o) {
        NetherLinkNeoForge.INSTANCE.sendAsync(o);
    }

    // ------------------------------------------------------------------
    // 卡片渲染
    // ------------------------------------------------------------------

    /** 分隔线（与 Paper 端同款 16 个 ━）。 */
    private static Component cardRule() {
        return Component.literal(" ━━━━━━━━━━━━━━━".repeat(1) + "━━━━━━━━━━━━━━")
                .withStyle(ChatFormatting.DARK_GRAY);
    }

    /** 一个带 hover 的可点击按钮（自定义点击回调）。 */
    private static Component actionButton(String label, ChatFormatting color,
                                          String hover, ClickEvent event) {
        return Component.literal(label)
                .withStyle(style -> style
                        .withColor(color)
                        .withBold(true)
                        .withClickEvent(event)
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal(hover))));
    }

    private static Component styled(String text, ChatFormatting color, boolean bold) {
        MutableComponent c = Component.literal(text).withStyle(color);
        return bold ? c.withStyle(ChatFormatting.BOLD) : c;
    }

    void sendConfirmCard(ServerPlayer player, int token, JsonObject card) {
        try {
            String title = card.has("title") ? card.get("title").getAsString() : "确认请求";
            player.sendSystemMessage(cardRule());
            player.sendSystemMessage(Component.literal("")
                    .append(styled("      ✦ ", ChatFormatting.GRAY, false))
                    .append(styled(title, ChatFormatting.GOLD, true))
                    .append(styled(" ✦", ChatFormatting.GRAY, false)));
            player.sendSystemMessage(Component.empty());
            JsonArray lines = card.has("lines") ? card.getAsJsonArray("lines") : new JsonArray();
            for (JsonElement le : lines) {
                JsonObject line = le.getAsJsonObject();
                MutableComponent row = Component.literal("  ")
                        .withStyle(ChatFormatting.GRAY)
                        .append(styled(line.get("label").getAsString() + ": ",
                                ChatFormatting.GRAY, false));
                if (line.has("items")) {
                    Map<String, ItemStack> slotCache = new HashMap<>();
                    for (JsonElement ie : line.getAsJsonArray("items")) {
                        JsonObject it = ie.getAsJsonObject();
                        String id = it.has("id") ? it.get("id").getAsString() : "";
                        int n = it.has("count") ? it.get("count").getAsInt() : 1;
                        ItemStack show = cardItemStack(player, line, it, id, n, slotCache);
                        // 名字回落链（2026-10-16）：有 custom_name 就用它，
                        // 没有才用 AI 给的兜底名，再没有就用物品的本地化名。
                        String disp = cardItemName(it, show, id);
                        // 🔴 show 为 EMPTY 时不能造 ItemStackTemplate(对 AIR 抛
                        //    IllegalStateException)—— 整张卡会渲染失败(真机踩过)。
                        //    空物品退回纯文本, 卡片宁可少个悬停也不能发不出去。
                        MutableComponent chunk = Component.literal("[" + disp + "]")
                                .withStyle(ChatFormatting.AQUA);
                        if (!show.isEmpty()) {
                            chunk = chunk.withStyle(style -> style
                                    .withColor(ChatFormatting.AQUA)
                                    .withHoverEvent(itemHover(show)));
                        }
                        row.append(chunk).append(Component.literal(" ×" + n + "  ")
                                .withStyle(ChatFormatting.WHITE));
                    }
                }
                if (line.has("text")) {
                    row.append(styled(line.get("text").getAsString(),
                            ChatFormatting.WHITE, false));
                }
                player.sendSystemMessage(row);
            }
            if (card.has("cost_value") && card.get("cost_value").getAsInt() > 0) {
                player.sendSystemMessage(Component.literal("  花费 ")
                        .withStyle(ChatFormatting.WHITE)
                        .append(styled(String.valueOf(card.get("cost_value").getAsInt()),
                                ChatFormatting.YELLOW, false))
                        .append(Component.literal(" 好感").withStyle(ChatFormatting.WHITE)));
            }
            player.sendSystemMessage(Component.empty());
            String ch = card.has("confirm_hover") ? card.get("confirm_hover").getAsString() : "同意";
            String xh = card.has("cancel_hover") ? card.get("cancel_hover").getAsString() : "否决，无消耗";
            sendButtons(player, token, ch, xh);
            player.sendSystemMessage(cardRule());
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("渲染确认卡失败（{}）",
                    player.getScoreboardName(), e);
        }
    }

    /**
     * 一个物品条目该显示的中文名（回落链，与 Paper 同口径，2026-10-16）。
     *
     * ① frame 里的 `name`（AstrBot 已解析 display_name / fallback_display_name）
     * ② 物品自己的名字：`getHoverName()` —— 有 custom_name 就是它，
     *    没有就是**物品的本地化名**（如「钻石剑」）
     * ③ frame 里的 `fallback_display_name`
     * ④ 原始 id
     *
     * ⚠️ 顺序是用户定的：**有 custom_name 就用 custom_name**，没有才用兜底名。
     */
    private static String cardItemName(JsonObject it, ItemStack stack, String id) {
        // ① 物品自己的 custom_name —— **最高优先**：用户规格「有 custom_name
        //    就用 custom_name，没有才用 fallback_display_name」。
        //    ⚠️ 排在 AI 给的 `name` **之前**：改过名的剑该显示真名「龙鳞」，
        //    而不是 AI 随口给的「钻石剑」。
        //    `getHoverName()` 在**没有** custom_name 时会返回本地化名，
        //    所以这里必须显式判 `CUSTOM_NAME` 组件，不能直接拿它比。
        if (stack != null && !stack.isEmpty()
                && stack.has(net.minecraft.core.component.DataComponents.CUSTOM_NAME)) {
            String cn = ItemTool.plain(stack.get(net.minecraft.core.component.DataComponents.CUSTOM_NAME));
            if (cn != null && !cn.isEmpty()) {
                return cn;
            }
        }
        // ② AI 给的名字（`display_name`，给**新物品**起的名字）
        String nm = it.has("name") && !it.get("name").getAsString().isEmpty()
                ? it.get("name").getAsString() : "";
        if (!nm.isEmpty()) {
            return nm;
        }
        // ③ AI 给的兜底中文名
        String fb = it.has("fallback_display_name")
                && !it.get("fallback_display_name").getAsString().isEmpty()
                ? it.get("fallback_display_name").getAsString() : "";
        if (!fb.isEmpty()) {
            return fb;
        }
        // ④ 本地化名（`getHoverName()` 在没有 custom_name 时给的就是它）
        if (stack != null && !stack.isEmpty()) {
            String real = ItemTool.plain(stack.getHoverName());
            if (real != null && !real.isEmpty()) {
                return real;
            }
        }
        return id;
    }

    private void sendButtons(ServerPlayer player, int token, String ch, String xh) {
        // 载荷用 NBT（ClickEvent.Custom 的 payload 是 Optional<Tag>）：
        // {"t": token} → CompoundTag
        net.minecraft.nbt.CompoundTag pt = new net.minecraft.nbt.CompoundTag();
        pt.putInt("t", token);
        player.sendSystemMessage(Component.literal("  ")
                .append(actionButton("[ 确认 ]", ChatFormatting.GREEN, ch,
                        new ClickEvent.Custom(CLICK_CONFIRM, java.util.Optional.of(pt))))
                .append(Component.literal("    "))
                .append(actionButton("[ 取消 ]", ChatFormatting.RED, xh,
                        new ClickEvent.Custom(CLICK_CANCEL, java.util.Optional.of(pt)))));
    }

    /**
     * 物品 → 带完整组件的悬停（{@link ItemStackTemplate} 带组件，与 Paper 的 asHoverEvent 同口径）。
     * 🔴 空物品必须返回 null（ItemStackTemplate 构造器对 AIR 抛 IllegalStateException，
     * 一张卡里任何一个物品空着都会让整张卡渲染失败 —— 2026-10-15 探针真机踩过）。
     */
    private static HoverEvent itemHover(ItemStack show) {
        if (show.isEmpty()) {
            return null;
        }
        return new HoverEvent.ShowItem(new ItemStackTemplate(
                show.getItem().builtInRegistryHolder(),
                Math.max(1, Math.min(show.getCount(), 99)),
                show.getComponentsPatch()));
    }

    /**
     * 卡片上要显示的那件物品（三条路：项带 slot → 读真实那件 / 组件合并预览；项带 components → 造；
     * 裸 id → 造）。与 Paper 端 cardItemStack 逐条对应。
     */
    private ItemStack cardItemStack(ServerPlayer player, JsonObject line, JsonObject it,
                                    String id, int n, Map<String, ItemStack> slotCache) {
        String comps = it.has("components") && !it.get("components").isJsonNull()
                ? it.get("components").getAsString() : "";
        if (it.has("slot")) {
            String slot = it.get("slot").getAsString();
            ItemStack real = slotCache.computeIfAbsent(slot, s -> ItemTool.readSlot(player, s));
            if (!real.isEmpty()) {
                ItemStack shown = comps.isEmpty() ? real : items.buildMergedItem(real, comps);
                if (!shown.isEmpty()) {
                    return shown;
                }
                NetherLinkNeoForge.LOGGER.warn("卡片的合并预览造不出来，退回原物品 | slot={} components={}",
                        slot, comps);
                return real;
            }
            return ItemStack.EMPTY;
        }
        if (comps.isEmpty() && line.has("slots")) {
            for (JsonElement se : line.getAsJsonArray("slots")) {
                String slot = se.getAsString();
                ItemStack real = slotCache.computeIfAbsent(slot, s -> ItemTool.readSlot(player, s));
                if (!real.isEmpty()) {
                    return real;
                }
            }
        }
        String full = id.contains(":") ? id : "minecraft:" + id;
        ItemStack one = comps.isEmpty() ? ItemStack.EMPTY : items.buildItem(full, 1, comps);
        if (one.isEmpty()) {
            if (!comps.isEmpty()) {
                NetherLinkNeoForge.LOGGER.warn("卡片物品的组件造不出来，悬停退回裸物品 | id={} components={}",
                        id, comps);
            }
            one = items.buildItem(full, Math.max(1, Math.min(n, 99)), "");
        }
        return one;
    }

    // ------------------------------------------------------------------
    // steps 执行
    // ------------------------------------------------------------------

    void runSteps(ServerPlayer player, int token) {
        Pending pending = pendingActions.remove(token);
        if (pending == null) {
            // 🔴 这里**只私聊、绝不回报 AstrBot**：token 已经从 map 里消失，
            //    没有消费方能正确接它；而且同一 token 的 true/false 两条异步
            //    回执没有顺序保证，false 抢先到达会让 AstrBot 按失败处理 ——
            //    「物品已给、好感不扣」。不发就消除了这个竞态。
            //    两种来源：成功执行后连点第二次 / 过期被清理后第一次点。
            String msg = usedActions.containsKey(token)
                    ? "这条确认已经处理过了。"
                    : "确认已失效，请重新发起。本次没有扣任何东西。";
            failSound.accept(player);
            player.sendSystemMessage(Component.literal(msg).withStyle(ChatFormatting.RED));
            return;
        }
        executePending(player, pending, token, false);
    }

    /**
     * 执行一条待办的 steps：过期检查 → 复核快照 → 预校验 → 歧义检查 → 动手 → 回报。
     *
     * <p>玩家点确认（{@link #runSteps}）与 AstrBot 的即时执行（{@link #handleActionRun}）
     * 都走这里 —— **同一套复核**。{@code silent} = 不私聊玩家：即时执行的玩家没看到过卡片，
     * 突然冒出一句「物品已变动」只会莫名其妙；原因回报给 AstrBot，由 AI 决定怎么跟他说。
     */
    private void executePending(ServerPlayer player, Pending pending, int token,
                               boolean silent) {
        java.util.function.Consumer<String> tell = msg -> {
            if (!silent) {
                failSound.accept(player);
                player.sendSystemMessage(Component.literal(msg).withStyle(ChatFormatting.RED));
            }
        };
        String rawSteps = pending.steps;
        // 🔴 **过期检查**：卡片点击回调的 lifetime 是 1 小时，而 AstrBot 的
        //    action_confirm_ttl 默认只有 120 秒。AstrBot 认不出 token 时不会
        //    结算好感 —— 这里若还照做，就是「物品照给、好感不扣」。
        if (System.currentTimeMillis() > pending.deadline) {
            String msg = "确认已过期，请重新发起。本次没有扣任何东西。";
            tell.accept(msg);
            reportActionResult(token, player.getScoreboardName(), false, msg);
            return;
        }
        if (!silent) {
            // 记下 token 已进入执行：连点第二次时给「已经处理过了」，不再重复执行
            usedActions.put(token, System.currentTimeMillis());
        }
        try {
            // ⓪ **复核发卡时的快照**：玩家可能在「看到卡」与「点确认」之间
            //    把那一格的物品换掉/拿走。换货后仍按卡片执行 = 扣错东西，
            //    所以这里先逐槽比对，任一不符就整体拒绝、一个都不动。
            for (Map.Entry<String, ItemStack> e : pending.snapshot.entrySet()) {
                String slot = e.getKey();
                ItemStack now = ItemTool.readSlot(player, slot);
                String problem = snapshotProblem(
                        e.getValue(), now, needForSlot(rawSteps, slot));
                if (problem != null) {
                    String msg = "槽位 " + slot + "：" + problem;
                    tell.accept(msg);
                    reportActionResult(token, player.getScoreboardName(), false, msg);
                    return;
                }
            }
            JsonArray steps = JsonParser.parseString(rawSteps).getAsJsonArray();
            // ① 预校验：所有会失败的先干跑，任一不过整体中止
            for (JsonElement se : steps) {
                JsonObject st = se.getAsJsonObject();
                String op = st.get("op").getAsString();
                String problem = null;
                if ("check".equals(op)) {
                    if (st.has("slot")) {
                        String slot = st.get("slot").getAsString();
                        int need = st.get("count").getAsInt();
                        int have = ItemTool.countSlot(player, slot);
                        if (have < need) {
                            problem = have == 0
                                    ? "那一格是空的：" + slot
                                    : "槽位 " + slot + " 上只有 " + have + " 个，不够 " + need;
                        } else if (st.has("id")) {
                            // check 带 id = AstrBot 挑槽位时看到的就是这个东西。没有确认卡，
                            // 玩家没机会看一眼再换：那一格现在换了别的东西就一个都不拿
                            String want = st.get("id").getAsString();
                            if (!want.contains(":")) {
                                want = "minecraft:" + want;
                            }
                            ItemStack cur = ItemTool.readSlot(player, slot);
                            if (cur.isEmpty() || !want.equalsIgnoreCase(ItemTool.itemId(cur))) {
                                problem = "槽位 " + slot + " 上现在不是「" + stepLabel(st, want)
                                        + "」，东西被动过了，一个都没拿";
                            }
                        }
                    } else {
                        String id = st.get("item").getAsString();
                        int need = st.get("count").getAsInt();
                        int have = items.countItem(player, id);
                        if (have < need) {
                            problem = "材料不足：⌜" + id + "⌝ 需要 " + need + "，你有 " + have;
                        }
                    }
                } else if ("give".equals(op)) {
                    String id = st.get("item").getAsString();
                    String comps = stepComponents(st);
                    if (items.buildItem(id, 1, comps).isEmpty()) {
                        problem = "物品写法有问题，服务器造不出来：" + id
                                + (comps.isEmpty() ? "" : "[" + comps + "]");
                    }
                } else if ("modify".equals(op)) {
                    problem = validateModify(player, st);
                }
                if (problem != null) {
                    tell.accept(problem);
                    reportActionResult(token, player.getScoreboardName(), false, problem);
                    return;
                }
            }
            // ①b 歧义检查：按类型扣时同种物品散落多格 → 拒绝并列出格位
            for (JsonElement se : steps) {
                JsonObject st = se.getAsJsonObject();
                if (!"clear".equals(st.get("op").getAsString()) || st.has("slot")) {
                    continue;
                }
                String id = st.get("item").getAsString();
                java.util.List<String> where = items.slotsHolding(player, id);
                if (where.size() >= 2) {
                    String problem = "⌜" + id + "⌝ 在你背包里有 " + where.size()
                            + " 件，分散在 " + String.join("、", where)
                            + " —— 要交哪一件？请说清（或用槽位写法）。本次没有扣任何东西。";
                    tell.accept(problem);
                    reportActionResult(token, player.getScoreboardName(), false, problem);
                    return;
                }
            }
            // ② 全通过才动手
            for (JsonElement se : steps) {
                JsonObject st = se.getAsJsonObject();
                if ("check".equals(st.get("op").getAsString())) {
                    continue;
                }
                String err = applyStep(player, st);
                if (err != null) {
                    tell.accept(err);
                    reportActionResult(token, player.getScoreboardName(), false, err);
                    return;
                }
            }
            if (!silent) {
                successSound.accept(player);
            }
            reportActionResult(token, player.getScoreboardName(), true, "");
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("执行 steps 失败（{}）: {}",
                    player.getScoreboardName(), e.getMessage());
            if (!silent) {
                failSound.accept(player);
            }
            reportActionResult(token, player.getScoreboardName(), false, "执行异常：" + e.getMessage());
        }
    }

    /**
     * 该槽位在 steps 里要求的最少数量：找它的 `check` 步取 `count`；
     * 没有 `check`（keep / modify 只要求那一格非空）按 1 算。
     *
     * <p>解析失败也返回 1：复核只是**额外**的下界保护，真正的错误留给预校验报。
     */
    private static int needForSlot(String rawSteps, String slot) {
        try {
            JsonArray steps = JsonParser.parseString(rawSteps).getAsJsonArray();
            for (JsonElement se : steps) {
                JsonObject st = se.getAsJsonObject();
                if ("check".equals(st.has("op") ? st.get("op").getAsString() : "")
                        && st.has("slot")
                        && slot.equals(st.get("slot").getAsString())
                        && st.has("count")) {
                    return st.get("count").getAsInt();
                }
            }
        } catch (Exception e) {
            // 见 javadoc：宁可按 1，也不在这里阻断
        }
        return 1;
    }

    /**
     * 点击复核的**判据**（静态、不依赖 `ServerPlayer`）。
     *
     * <p>⚠️ 原版没有 `isSimilar`：{@link ItemStack#isSameItemSameComponents} 比较
     * 物品类型 + 组件（**不比数量**），与 Paper 的 `isSimilar` 同口径；数量单独判。
     *
     * @param snapshot 发卡时克隆下来的物品；**null = 发卡时那一格是空的**
     * @param now      点击时那一格的物品
     * @param need     至少要有多少（见 {@link #needForSlot}）
     * @return null = 通过；否则是给玩家看的原因
     */
    static String snapshotProblem(ItemStack snapshot, ItemStack now, int need) {
        if (snapshot == null || now == null || now.isEmpty()
                || !ItemStack.isSameItemSameComponents(now, snapshot)) {
            return "物品已变动，请重新下单。本次没有扣任何东西。";
        }
        if (now.getCount() < need) {
            return "数量不够了，请重新下单。";
        }
        return null;
    }

    /** 步骤的显示名（step 里的 name，缺了就用物品 id）。 */
    private static String stepLabel(JsonObject st, String id) {
        return st.has("name") && !st.get("name").getAsString().isEmpty()
                ? st.get("name").getAsString() : id;
    }

    private static String stepComponents(JsonObject st) {
        return st.has("components") && !st.get("components").isJsonNull()
                ? st.get("components").getAsString() : "";
    }

    private String validateModify(ServerPlayer player, JsonObject st) {
        String slot = st.get("slot").getAsString();
        ItemStack cur = ItemTool.readSlot(player, slot);
        if (cur.isEmpty()) {
            return "那个槽位是空的：" + slot;
        }
        String spec = st.get("raw").getAsString();
        ItemStack built = items.buildMergedItem(cur, spec);
        if (built.isEmpty()) {
            return "组件写法有问题，服务器造不出来：" + spec;
        }
        String[] why = new String[1];
        return applyEnchants(built, st, why).isEmpty() ? why[0] : null;
    }

    private String applyStep(ServerPlayer player, JsonObject st) {
        String op = st.get("op").getAsString();
        // command 步必须最先看（没有 item/slot 键）
        if ("command".equals(op)) {
            String cmd = st.has("cmd") ? st.get("cmd").getAsString() : "";
            if (cmd.isEmpty()) {
                return "命令是空的（动作模板没渲染出东西）";
            }
            return runConsoleCommand(cmd);
        }
        if ("modify".equals(op)) {
            return applyModify(player, st);
        }
        if (st.has("slot")) {
            String slot = st.get("slot").getAsString();
            int n = st.get("count").getAsInt();
            if ("clear".equals(op)) {
                return takeSlot(player, slot, n);
            }
            return "槽位寻址只支持 check / clear，实际：" + op;
        }
        String id = st.get("item").getAsString();
        int n = st.get("count").getAsInt();
        String comps = stepComponents(st);
        if ("clear".equals(op)) {
            return takeItems(player, id, n);
        }
        if ("give".equals(op)) {
            return giveItems(player, id, n, comps);
        }
        return "未知的步骤类型：" + op;
    }

    /** 以控制台身份跑一条命令（与 runCommand 同一捕获方式）。 */
    private String runConsoleCommand(String cmd) {
        try {
            CommandCapture capture = new CommandCapture();
            var source = server.createCommandSourceStack()
                    .withSource(capture)
                    .withCallback(capture)
                    .withPermission(net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS);
            server.getCommands().performPrefixedCommand(source, cmd);
            return capture.ok() ? null
                    : "命令执行失败：" + cmd + "（" + capture.text() + "）";
        } catch (Exception e) {
            return "命令执行出错：" + cmd + "（" + e.getMessage() + "）";
        }
    }

    /** 改玩家已有物品的组件（合并、原地替换同一格）。 */
    private String applyModify(ServerPlayer player, JsonObject st) {
        String slot = st.get("slot").getAsString();
        ItemStack cur = ItemTool.readSlot(player, slot);
        if (cur.isEmpty()) {
            return "那个槽位是空的：" + slot;
        }
        String spec = st.get("raw").getAsString();
        ItemStack built = items.buildMergedItem(cur, spec);
        if (built.isEmpty()) {
            return "组件写法有问题，服务器造不出来：" + spec;
        }
        // 附魔的增删套在**真物品**上（见 applyEnchants 的说明）
        String[] why = new String[1];
        ItemStack fixed = applyEnchants(built, st, why);
        if (fixed.isEmpty()) {
            return why[0];
        }
        ItemTool.writeSlot(player, slot, fixed);
        return null;
    }

    /**
     * 附魔的增删（步骤 / 试造带 {@code enchant_add} / {@code enchant_remove} 时；都不带原样返回）：
     * 以 {@code built} **现有的**附魔为底，列进 remove 的删掉、add 里的**同名覆盖**，
     * 其余一个不动。
     *
     * 🔴 必须在 MC 端、在**真物品**上做：AstrBot 那边读不到物品原有的附魔
     *    （见 {@link #componentsSnbt}），让它拼「整套附魔」等于把原有附魔冲掉 ——
     *    Paper 端在 2026-10-11 踩过「改个名把附魔改没了」。
     *
     * @param why  失败时 why[0] = 给 AI 看的原因
     * @return 改好的新物品；失败返回 {@link ItemStack#EMPTY}
     */
    private ItemStack applyEnchants(ItemStack built, JsonObject spec, String[] why) {
        JsonElement addE = spec.get("enchant_add");
        JsonElement removeE = spec.get("enchant_remove");
        JsonObject add = addE != null && addE.isJsonObject() ? addE.getAsJsonObject() : null;
        JsonArray remove = removeE != null && removeE.isJsonArray() ? removeE.getAsJsonArray() : null;
        if (add == null && remove == null) {
            return built;
        }
        Map<String, Integer> levels = ItemTool.enchantments(built);
        if (remove != null) {
            for (JsonElement re : remove) {
                String id = re.getAsString();
                // 物品上没有的附魔不删：收了「删附魔」的钱却什么都没发生，AI 还以为删掉了
                if (levels.remove(id) == null) {
                    why[0] = "这件物品上没有附魔 " + ItemTool.shortEnchant(id);
                    return ItemStack.EMPTY;
                }
            }
        }
        java.util.List<String> added = new java.util.ArrayList<>();
        if (add != null) {
            for (Map.Entry<String, JsonElement> ae : add.entrySet()) {
                levels.put(ae.getKey(), ae.getValue().getAsInt());
                added.add(ItemTool.shortEnchant(ae.getKey()));
            }
        }
        StringBuilder sb = new StringBuilder("enchantments={");
        boolean first = true;
        for (Map.Entry<String, Integer> e : levels.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('"').append(e.getKey()).append("\":").append(e.getValue());
        }
        ItemStack out = items.buildMergedItem(built, sb.append('}').toString());
        if (out.isEmpty()) {
            // 原有的都是服务器自己认得的名字：造不出来只可能是 add 里有不认识的附魔
            why[0] = "没有这种附魔：" + String.join("、", added);
        }
        return out;
    }

    /** 发物品；超一组按组补；背包满了掉地上（与 /give 行为一致，不算失败）。 */
    private String giveItems(ServerPlayer player, String id, int n, String components) {
        ItemStack proto = items.buildItem(id, 1, components);
        if (proto.isEmpty()) {
            return "物品写法有问题，服务器造不出来：" + id
                    + (components.isEmpty() ? "" : "[" + components + "]");
        }
        int max = Math.max(1, proto.getMaxStackSize());
        int left = n;
        while (left > 0) {
            int chunk = Math.min(left, max);
            ItemStack part = proto.copy();
            part.setCount(chunk);
            if (!player.getInventory().add(part)) {
                var leftover = part.copy();
                var drop = player.createItemStackToDrop(leftover, true, false);
                if (drop != null) {
                    player.level().addFreshEntity(drop);
                }
            }
            left -= chunk;
        }
        return null;
    }

    /** 从背包按类型扣 n 个（判据与 countItem 完全一致）。 */
    private String takeItems(ServerPlayer player, String id, int n) {
        ItemStack proto = items.buildItem(id, 1, "");
        if (proto.isEmpty()) {
            return "物品写法有问题：" + id;
        }
        int left = n;
        for (int i = 0; i < 36 && left > 0; i++) {
            ItemStack it = player.getInventory().getItem(i);
            if (it.getItem() != proto.getItem()) {
                continue;
            }
            int take = Math.min(left, it.getCount());
            it.shrink(take);
            left -= take;
        }
        for (EquipmentSlot es : new EquipmentSlot[]{EquipmentSlot.MAINHAND,
                EquipmentSlot.OFFHAND, EquipmentSlot.HEAD, EquipmentSlot.CHEST,
                EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
            if (left <= 0) {
                break;
            }
            ItemStack it = player.getItemBySlot(es);
            if (it.getItem() != proto.getItem()) {
                continue;
            }
            int take = Math.min(left, it.getCount());
            it.shrink(take);
            player.setItemSlot(es, it.getCount() <= 0 ? ItemStack.EMPTY : it);
            left -= take;
        }
        return left > 0 ? "扣材料时发现不够（应有 " + n + "，差 " + left + "）" : null;
    }

    /** 从指定槽位扣 n 个。 */
    private String takeSlot(ServerPlayer player, String slot, int n) {
        ItemStack it = ItemTool.readSlot(player, slot);
        if (it.isEmpty()) {
            return "那个槽位是空的：" + slot;
        }
        if (it.getCount() < n) {
            return "槽位 " + slot + " 上只有 " + it.getCount() + " 个，不够 " + n + " 个";
        }
        it.shrink(n);
        ItemTool.writeSlot(player, slot, it.getCount() <= 0 ? ItemStack.EMPTY : it);
        return null;
    }

    /** 回报 AstrBot：执行结果（它据此决定扣不扣好感）。 */
    void reportActionResult(int token, String player, boolean ok, String detail) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "action_result");
        o.addProperty("token", token);
        o.addProperty("player", player);
        o.addProperty("ok", ok);
        o.addProperty("detail", detail);
        NetherLinkNeoForge.INSTANCE.sendAsync(o);
    }
}

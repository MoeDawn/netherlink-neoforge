package dev.eyf.netherlink.neoforge;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import org.slf4j.Logger;

import net.minecraft.ChatFormatting;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.TextColor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dialog.ActionButton;
import net.minecraft.server.dialog.CommonButtonData;
import net.minecraft.server.dialog.CommonDialogData;
import net.minecraft.server.dialog.Dialog;
import net.minecraft.server.dialog.DialogAction;
import net.minecraft.server.dialog.Input;
import net.minecraft.server.dialog.MultiActionDialog;
import net.minecraft.server.dialog.action.CustomAll;
import net.minecraft.server.dialog.body.PlainMessage;
import net.minecraft.server.dialog.input.TextInput;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.TeamColor;

/**
 * 组队的界面与接线（Fabric 端）。规则与文案在 {@link TeamData}（三端逐字相同），这里只管怎么画、怎么接。
 * ⚠️ 本文件在 Fabric 与 NeoForge 两端<b>只差包名一行</b>；改任何一端时另一端同步。
 *
 * <ul>
 *   <li>聊天按钮：{@link ClickEvent.Custom}（{@code netherlink:menu}，与 {@link MenuFlow} 同一套一次性 key）；</li>
 *   <li>创建 / 改名字：原版 26.x 的对话框（{@link MultiActionDialog}；1.21.6 以下的客户端不认）。按钮动作用
 *       {@link CustomAll} —— 客户端点的时候把输入框里的值全部打包，经同一条自定义点击通道回到服务端
 *       （{@code netherlink:dialog}，由 {@link ActionFlow#onClick} 分发）；</li>
 *   <li>名字上色：把队伍镜像到原版记分板队伍（{@code nl_<队伍id>}，条目是玩家名）。数据在
 *       {@code netherlink-team-data.json}，记分板只是镜像 —— 启动时重建、开关关掉或停服时撤掉；</li>
 *   <li>队内 PVP：伤害事件里问 {@link #blocksPvp}，该拦就由调用方取消这次伤害；</li>
 *   <li>存盘：当前线程把数据整理好交给后台线程，带版本号（见 {@link #writeData}），主线程不碰磁盘。</li>
 * </ul>
 */
public final class TeamFlow {

    /** 组队配置（NetherLinkConfig 读进来的一组；键名与默认值同 Paper 端）。 */
    static final class TeamConfig {
        boolean enable = true;
        int maxSize = TeamData.DEFAULT_MAX_SIZE;
        int maxTeams = TeamData.DEFAULT_MAX_TEAMS;
        boolean pvpDefault = TeamData.DEFAULT_PVP_DEFAULT;
        boolean nameColor = true;
        String defaultName = TeamData.DEFAULT_NAME;
        int pageSize = 8;       // 队伍列表、邀请名单每页几条；0 或负数 = 不分页
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type MAP_TYPE = new TypeToken<Map<String, Object>>() { }.getType();

    /** 镜像到记分板时，原版队伍的名字前缀（只认领这个前缀的，别的模组建的不碰）。 */
    private static final String VANILLA_PREFIX = "nl_";
    /** 打了队友的人多久内不重复收到提醒。 */
    private static final long NOTICE_INTERVAL_MS = 3000L;

    private final TeamConfig cfg = new TeamConfig();
    private final TeamData data = new TeamData();

    /** 伤害事件只读这一份（见 {@link TeamData#snapshot}）；每次改动后整份换掉。 */
    private volatile Map<UUID, TeamData.View> view = Map.of();

    /** 攻击者上一次收到「打不到队友」提醒的时刻。 */
    private final Map<UUID, Long> lastNotice = new ConcurrentHashMap<>();

    /** 存盘的版本号：每改一次数据加一。晚到的旧写靠它放弃，不让旧数据盖掉新的。 */
    private volatile int dataVersion;

    private final MinecraftServer server;
    private final ActionFlow actions;
    private final Logger log;
    /** 队伍数据的存盘文件（{@code netherlink-team-data.json}）。 */
    private final Path dataFile;
    /** 「返回」去哪（主菜单）。 */
    private Consumer<ServerPlayer> mainMenu = p -> {
    };
    /** 「组队」两个字：就是主菜单那个按钮的配置值（默认值见 TeamData.Text）。 */
    private String label = TeamData.Text.DEFAULT_LABEL;
    /** 办成了 / 没办成的音效（都是 MenuFlow 的）；主类接上，没接就不响。点按钮的那一声在 ActionFlow 里统一放。 */
    private Consumer<ServerPlayer> successSound = p -> {
    };
    private Consumer<ServerPlayer> failSound = p -> {
    };

    TeamFlow(MinecraftServer server, ActionFlow actions, Logger log, Path dataFile) {
        this.server = server;
        this.actions = actions;
        this.log = log;
        this.dataFile = dataFile;
    }

    TeamConfig config() {
        return cfg;
    }

    boolean enabled() {
        return cfg.enable;
    }

    /** 这个人现在有没有队伍（主菜单据此决定那颗按钮叫「组队」还是「我的队伍」）。 */
    boolean hasTeam(ServerPlayer player) {
        return data.teamOf(player.getUUID()) != null;
    }

    /** 「返回」去哪（主菜单）。 */
    void setMainMenu(Consumer<ServerPlayer> opener) {
        this.mainMenu = opener;
    }

    /** 主菜单上那个按钮叫什么，这一页的抬头也叫什么。 */
    void setLabel(String label) {
        if (label != null && !label.isBlank()) {
            this.label = label;
        }
    }

    /** 接上组队操作的结果音效：办成了响一声，没办成（红字）响另一声。 */
    void setResultSounds(Consumer<ServerPlayer> success, Consumer<ServerPlayer> fail) {
        this.successSound = success;
        this.failSound = fail;
    }

    /** 把配置里的组队键套上来（键缺失用默认值，与 Paper 端口径一致）。 */
    void configure(NetherLinkConfig c) {
        cfg.enable = c.teamEnable;
        cfg.maxSize = c.teamMaxSize;
        cfg.maxTeams = c.teamMaxTeams;
        cfg.pvpDefault = c.teamPvpDefault;
        cfg.nameColor = c.teamNameColor;
        cfg.defaultName = c.teamDefaultName;
        cfg.pageSize = c.menuPlayerPageSize;
        data.limits.maxSize = cfg.maxSize;
        data.limits.maxTeams = cfg.maxTeams;
        data.limits.pvpDefault = cfg.pvpDefault;
        data.limits.defaultName = cfg.defaultName;
    }

    // ------------------------------------------------------------------
    // 存盘
    // ------------------------------------------------------------------

    /** 读 {@code netherlink-team-data.json}。没有这个文件、或它坏了，都当没有队伍。 */
    void loadData() {
        if (Files.isRegularFile(dataFile)) {
            try {
                JsonObject o = JsonParser.parseString(
                        Files.readString(dataFile, StandardCharsets.UTF_8)).getAsJsonObject();
                data.load(GSON.<Map<String, Object>>fromJson(o, MAP_TYPE));
            } catch (Exception e) {
                log.warn("读 team-data.json 失败（当作没有队伍）: {}", e.getMessage());
            }
        }
        refresh();
    }

    /**
     * 把队伍写回文件。
     *
     * <p>🔴 **写盘不占主线程**：数据在当前线程整理成普通 Map / List，再交给后台线程。
     * 后台线程之间不保证先后，所以带一个版本号（见 {@link #writeData}）。
     */
    private void saveData() {
        final Object teams = data.toMap().get("teams");
        final int version = ++dataVersion;
        CompletableFuture.runAsync(() -> writeData(teams, version));
    }

    /** 只在后台线程跑：把一份整理好的数据写进文件。写之前发现自己已经过时就不写。 */
    private void writeData(Object teams, int version) {
        try {
            if (version != dataVersion) {
                return;         // 已有更新的数据在排队或已写完，这份不要盖回去
            }
            JsonObject o = new JsonObject();
            o.addProperty("version", 1);
            o.add("teams", GSON.toJsonTree(teams));
            Files.createDirectories(dataFile.getParent());
            Files.writeString(dataFile, GSON.toJson(o) + "\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("写 team-data.json 失败（重启后会退回上一次存盘的队伍）: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 入口
    // ------------------------------------------------------------------

    /** 主菜单的「组队」按钮：没有队伍 → 队伍列表（点队名看成员，能加的直接加）；有队伍 → 队伍面板。 */
    void openTeamMenu(ServerPlayer player) {
        if (!cfg.enable) {
            return;
        }
        try {
            if (data.touch(player.getUUID(), player.getScoreboardName())) {
                saveData();
            }
            if (data.teamOf(player.getUUID()) == null) {
                sendTeamList(player, 1);
            } else {
                sendPanel(player);
            }
        } catch (Exception e) {
            log.warn("发送组队菜单失败（{}）: {}", player.getScoreboardName(), e.toString());
        }
    }

    /**
     * 没有队伍时的那一页：全部队伍一页页列出来，队名可点（点开看成员）；能加的后面标「允许加入」，
     * 满了 / 关闭的标「无法加入」（原因在悬停里）。最下面是「创建队伍」。
     */
    private void sendTeamList(ServerPlayer player, int page) {
        try {
            List<TeamData.Team> all = data.list();
            int size = pageSize();
            int pages = pageCount(all.size(), size);
            int current = Math.min(Math.max(1, page), pages);
            player.sendSystemMessage(header(label, 0x5555FF));
            if (all.isEmpty()) {
                player.sendSystemMessage(gray(TeamData.Text.noTeamsYet()));
            } else {
                player.sendSystemMessage(gray(TeamData.Text.teamListLine(
                        size == Integer.MAX_VALUE ? null : current, pages, all.size())));
                int from = (current - 1) * size;
                int to = (int) Math.min((long) all.size(), (long) from + size);
                for (TeamData.Team t : all.subList(from, to)) {
                    // 把队伍 id 捕获进闭包：点了再按 id 重查，队伍没了会如实说
                    final String id = t.id;
                    boolean canJoin = data.canJoin(t);
                    player.sendSystemMessage(Component.empty()
                            .append(button(TeamData.Text.DOT + t.name, t.color().rgb,
                                    Component.literal(TeamData.Text.hTeamEntry(t.joinOpen, data.isFull(t))),
                                    () -> sendTeamDetail(player, id)))
                            .append(styled(canJoin ? TeamData.Text.JOIN_ABLE : TeamData.Text.JOIN_BLOCKED,
                                    canJoin ? 0x55FF55 : 0x555555, false)));
                }
            }
            boolean canCreate = cfg.maxTeams <= 0 || all.size() < cfg.maxTeams;
            if (canCreate) {
                player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                        .append(button(TeamData.Text.CREATE, 0x55FF55, Component.literal(TeamData.Text.H_CREATE),
                                () -> showCreateDialog(player))));
            } else {
                player.sendSystemMessage(styled(TeamData.Text.teamLimitLine(cfg.maxTeams), 0x555555, false));
            }
            nav(player, all.isEmpty() ? 0 : current, pages, TeamData.Text.H_BACK_MAIN,
                    () -> sendTeamList(player, current - 1), () -> sendTeamList(player, current + 1),
                    () -> mainMenu.accept(player));
        } catch (Exception e) {
            log.warn("发送队伍列表失败（{}）: {}", player.getScoreboardName(), e.toString());
        }
    }

    /**
     * 点了列表里的一个队名：看这支队伍的成员和职位；能加就给「加入队伍」。队伍没了、或者自己已经有队伍了
     * （点了旧按钮），回到队伍列表。
     */
    private void sendTeamDetail(ServerPlayer player, String teamId) {
        TeamData.Team t = data.team(teamId);
        if (t == null || data.teamOf(player.getUUID()) != null) {
            sendTeamList(player, 1);
            return;
        }
        int color = t.color().rgb;
        player.sendSystemMessage(header(TeamData.Text.DOT + t.name, color));
        player.sendSystemMessage(gray(TeamData.Text.panelStatus(t, cfg.maxSize)));
        for (UUID m : t.members) {
            player.sendSystemMessage(memberRow(t, m, color));
        }
        boolean canJoin = data.canJoin(t);
        player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                .append(canJoin
                        ? button(TeamData.Text.JOIN, 0x55FF55, Component.literal(TeamData.Text.H_JOIN),
                                () -> doJoin(player, teamId))
                        : styled(TeamData.Text.cannotJoin(t.joinOpen), 0x555555, false)));
        player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                .append(button(TeamData.Text.BACK, 0xFF5555, Component.literal(TeamData.Text.H_BACK_LIST),
                        () -> sendTeamList(player, 1))));
    }

    /** 成员一行：职位标记 + 名字（队伍颜色）+「（队长）」「（管理员）」「（离线）」。队伍面板和队伍详情共用。 */
    private Component memberRow(TeamData.Team t, UUID m, int color) {
        TeamData.Role r = TeamData.roleIn(t, m);
        return Component.empty()
                .append(styled(TeamData.Text.memberMark(r), r == TeamData.Role.MEMBER ? 0xAAAAAA : 0xFFAA00, false))
                .append(styled(data.nameOf(m), color, false))
                .append(gray(TeamData.Text.memberSuffix(r, isOnline(m))));
    }


    private void doJoin(ServerPlayer player, String teamId) {
        after(player, data.join(player.getUUID(), player.getScoreboardName(), teamId));
    }

    /** 队伍面板：抬头是队伍名（队伍颜色），状态一行、成员每人一行，下面按身份给按钮。 */
    private void sendPanel(ServerPlayer player) {
        TeamData.Team t = data.teamOf(player.getUUID());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        TeamData.Role me = TeamData.roleIn(t, player.getUUID());
        int color = t.color().rgb;
        player.sendSystemMessage(header(t.name, color));
        player.sendSystemMessage(gray(TeamData.Text.panelStatus(t, cfg.maxSize)));
        for (UUID m : t.members) {
            player.sendSystemMessage(memberRow(t, m, color));
        }
        if (me == TeamData.Role.LEADER || me == TeamData.Role.ADMIN) {
            player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                    .append(button(TeamData.Text.pvpButton(t.pvp), 0xFFFF55,
                            Component.literal(TeamData.Text.hPvp(t.pvp)), () -> toggle(player, false)))
                    .append(Component.literal("  "))
                    .append(button(TeamData.Text.joinButton(t.joinOpen), 0xFFFF55,
                            Component.literal(TeamData.Text.hJoinOpen(t.joinOpen)), () -> toggle(player, true)))
                    .append(Component.literal("  "))
                    .append(button(TeamData.Text.KICK, 0xFFFF55,
                            Component.literal(TeamData.Text.H_KICK), () -> sendPicker(player, TeamData.Picker.KICK))));
        }
        player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                .append(button(TeamData.Text.INVITE, 0x55FFFF, Component.literal(TeamData.Text.H_INVITE),
                        () -> sendInvitePicker(player, 1))));
        if (me == TeamData.Role.LEADER) {
            player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                    .append(button(TeamData.Text.TRANSFER, 0x55FFFF, Component.literal(TeamData.Text.H_TRANSFER),
                            () -> sendPicker(player, TeamData.Picker.TRANSFER)))
                    .append(Component.literal("  "))
                    .append(button(TeamData.Text.RENAME, 0x55FFFF, Component.literal(TeamData.Text.H_RENAME),
                            () -> showRenameDialog(player)))
                    .append(Component.literal("  "))
                    .append(button(TeamData.Text.RECOLOR, 0x55FFFF, Component.literal(TeamData.Text.H_RECOLOR),
                            () -> showRecolorDialog(player))));
            player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                    .append(button(TeamData.Text.PROMOTE, 0x55FFFF, Component.literal(TeamData.Text.H_PROMOTE),
                            () -> sendPicker(player, TeamData.Picker.PROMOTE)))
                    .append(Component.literal("  "))
                    .append(button(TeamData.Text.DEMOTE, 0xAAAAAA, Component.literal(TeamData.Text.H_DEMOTE),
                            () -> sendPicker(player, TeamData.Picker.DEMOTE))));
            player.sendSystemMessage(styled(TeamData.Text.leaderLeave(), 0x555555, false));
            player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                    .append(button(TeamData.Text.DISBAND, 0xFF5555, Component.literal(TeamData.Text.H_DISBAND),
                            () -> askDisband(player))));
        } else {
            player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                    .append(button(TeamData.Text.LEAVE, 0xAAAAAA, Component.literal(TeamData.Text.H_LEAVE),
                            () -> doLeave(player))));
        }
        player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                .append(button(TeamData.Text.BACK, 0xFF5555, Component.literal(TeamData.Text.H_BACK_MAIN),
                        () -> mainMenu.accept(player))));
    }

    /** 开关队内 PVP（join = false）或开放 / 关闭加入（join = true）：按现在状态取反。 */
    private void toggle(ServerPlayer player, boolean join) {
        TeamData.Team t = data.teamOf(player.getUUID());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        TeamData.Result r = join
                ? data.setJoinOpen(player.getUUID(), !t.joinOpen)
                : data.setPvp(player.getUUID(), !t.pvp);
        after(player, r);
    }

    private void doLeave(ServerPlayer player) {
        after(player, data.leave(player.getUUID()));
    }

    private void askDisband(ServerPlayer player) {
        TeamData.Team t = data.teamOf(player.getUUID());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        sendConfirm(player, TeamData.Text.confirmDisband(t.name), TeamData.Text.YES_DISBAND, 0xFF5555,
                () -> after(player, data.disband(player.getUUID())));
    }

    /** 成员名单：移出 / 转让 / 任命 / 取消管理员共用，列谁由 TeamData 按各操作的规则定。 */
    private void sendPicker(ServerPlayer player, TeamData.Picker kind) {
        TeamData.Team t = data.teamOf(player.getUUID());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        List<UUID> targets = data.pickerTargets(player.getUUID(), kind);
        player.sendSystemMessage(header(TeamData.Text.pickerTitle(kind), 0x55FFFF));
        if (targets.isEmpty()) {
            player.sendSystemMessage(gray(TeamData.Text.noMembers()));
        } else {
            player.sendSystemMessage(gray(TeamData.Text.pickMember()));
            int color = t.color().rgb;
            for (UUID target : targets) {
                player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                        .append(button(data.nameOf(target), color, Component.literal(TeamData.Text.H_PICK),
                                () -> onPick(player, kind, target)))
                        .append(gray(TeamData.Text.memberSuffix(TeamData.roleIn(t, target), isOnline(target)))));
            }
        }
        player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                .append(button(TeamData.Text.BACK, 0xFF5555, Component.literal(TeamData.Text.H_BACK_PANEL),
                        () -> sendPanel(player))));
    }

    /** 点了名单里的一个人：移出、转让先确认（会改变别人的身份），任免管理员直接生效。 */
    private void onPick(ServerPlayer player, TeamData.Picker kind, UUID target) {
        switch (kind) {
            case KICK -> sendConfirm(player, TeamData.Text.confirmKick(data.nameOf(target)),
                    TeamData.Text.YES_KICK, 0xFF5555, () -> after(player, data.kick(player.getUUID(), target)));
            case TRANSFER -> sendConfirm(player, TeamData.Text.confirmTransfer(data.nameOf(target)),
                    TeamData.Text.YES_TRANSFER, 0xFFFF55, () -> after(player, data.transfer(player.getUUID(), target)));
            case PROMOTE -> after(player, data.promote(player.getUUID(), target));
            default -> after(player, data.demote(player.getUUID(), target));
        }
    }

    /** 确认卡：一句话 + [ 确认 ] [ 取消 ]。取消什么都不动，回到队伍面板。 */
    private void sendConfirm(ServerPlayer player, String text, String yesLabel, int yesColor, Runnable yes) {
        player.sendSystemMessage(gray("  " + text));
        player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                .append(button(yesLabel, yesColor, Component.literal(TeamData.Text.H_YES), yes))
                .append(Component.literal("    "))
                .append(button(TeamData.Text.CANCEL, 0xAAAAAA, Component.literal(TeamData.Text.H_CANCEL), () -> {
                    player.sendSystemMessage(gray(TeamData.Text.CANCELLED));
                    sendPanel(player);
                })));
    }

    // ------------------------------------------------------------------
    // 邀请
    // ------------------------------------------------------------------

    /** 邀请名单：在线、没有队伍、且还没被本队邀请的玩家。 */
    private void sendInvitePicker(ServerPlayer player, int page) {
        TeamData.Team t = data.teamOf(player.getUUID());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        try {
            long now = System.currentTimeMillis();
            List<ServerPlayer> targets = new ArrayList<>();
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                if (p.getUUID().equals(player.getUUID())
                        || data.teamOf(p.getUUID()) != null
                        || data.hasInvite(p.getUUID(), t.id, now)) {
                    continue;
                }
                targets.add(p);
            }
            targets.sort((a, b) -> a.getScoreboardName().compareTo(b.getScoreboardName()));
            int size = pageSize();
            int pages = pageCount(targets.size(), size);
            int current = Math.min(Math.max(1, page), pages);
            player.sendSystemMessage(header(TeamData.Text.INVITE, 0x55FFFF));
            if (targets.isEmpty()) {
                player.sendSystemMessage(gray(TeamData.Text.noInvitees()));
            } else {
                player.sendSystemMessage(gray(TeamData.Text.listLine(
                        size == Integer.MAX_VALUE ? null : current, pages, targets.size(),
                        TeamData.Text.UNIT_INVITEES)));
                int from = (current - 1) * size;
                int to = (int) Math.min((long) targets.size(), (long) from + size);
                for (ServerPlayer target : targets.subList(from, to)) {
                    // 目标按名字捕获进闭包，执行时重查：名单随玩家进出在变，名字才是身份
                    final String name = target.getScoreboardName();
                    player.sendSystemMessage(Component.empty().append(Component.literal(" "))
                            .append(button(TeamData.Text.INVITE_BUTTON, 0x55FF55,
                                    Component.literal(TeamData.Text.H_INVITE_ONE), () -> doInvite(player, name)))
                            .append(Component.literal(" "))
                            .append(styled(name, 0x55FF55, false)));
                }
            }
            final int cur = current;
            nav(player, targets.isEmpty() ? 0 : cur, pages, TeamData.Text.H_BACK_PANEL,
                    () -> sendInvitePicker(player, cur - 1), () -> sendInvitePicker(player, cur + 1),
                    () -> sendPanel(player));
        } catch (Exception e) {
            log.warn("发送邀请名单失败（{}）: {}", player.getScoreboardName(), e.toString());
        }
    }

    private void doInvite(ServerPlayer player, String targetName) {
        ServerPlayer target = server.getPlayerList().getPlayerByName(targetName);
        if (target == null || target.hasDisconnected()) {
            sendFail(player, red(TeamData.Text.gone(targetName)));
            return;
        }
        TeamData.Result r = data.invite(player.getUUID(), target.getUUID(), target.getScoreboardName(),
                System.currentTimeMillis());
        deliver(player, r);
        TeamData.Team t = data.teamOf(player.getUUID());
        if (r.ok && t != null) {
            sendInvitation(target, player.getScoreboardName(), t);
        }
    }

    /** 给被邀请的人两张按钮：同意 / 拒绝。队伍 id 封进闭包，过期或队伍没了点了会如实说。 */
    private void sendInvitation(ServerPlayer target, String inviterName, TeamData.Team t) {
        target.sendSystemMessage(Component.empty()
                .append(styled(inviterName, 0x55FF55, false))
                .append(gray(TeamData.Text.INVITE_HEAD))
                .append(styled(t.name, t.color().rgb, false))
                .append(gray(TeamData.Text.INVITE_TAIL)));
        final String id = t.id;
        target.sendSystemMessage(Component.empty().append(Component.literal(" "))
                .append(button(TeamData.Text.ACCEPT, 0x55FF55, Component.literal(TeamData.Text.H_ACCEPT),
                        () -> doAccept(target, id)))
                .append(Component.literal("  "))
                .append(button(TeamData.Text.DECLINE, 0xAAAAAA, Component.literal(TeamData.Text.H_DECLINE),
                        () -> doDecline(target, id))));
    }

    private void doAccept(ServerPlayer player, String teamId) {
        after(player, data.accept(player.getUUID(), player.getScoreboardName(), teamId,
                System.currentTimeMillis()));
    }

    private void doDecline(ServerPlayer player, String teamId) {
        deliver(player, data.decline(player.getUUID(), player.getScoreboardName(), teamId,
                System.currentTimeMillis()));
    }

    // ------------------------------------------------------------------
    // 对话框（创建 / 改名字 / 改颜色）
    // ------------------------------------------------------------------

    /**
     * 「创建队伍」对话框：一个输入框（预填默认名字）+ 十六个颜色按钮（4×4）+ 取消。点哪个颜色就用输入框里的名字建队。
     * 按钮动作用 CustomAll：客户端点的时候把输入框的值打包，经 {@code netherlink:dialog} 回来。
     */
    private void showCreateDialog(ServerPlayer player) {
        List<ActionButton> actions = new ArrayList<>();
        for (TeamData.TeamColor color : TeamData.TeamColor.values()) {
            actions.add(colorButton(color, (p, tag) ->
                    onCreate(p, color.key, tag.getStringOr(TeamData.Text.DIALOG_NAME_KEY, ""))));
        }
        showDialog(player, TeamData.Text.CREATE, TeamData.Text.D_CREATE_BODY, cfg.defaultName, actions);
    }

    /** 「改队伍名字」对话框：输入框预填现在的名字，[ 确定 ] 生效。 */
    private void showRenameDialog(ServerPlayer player) {
        TeamData.Team t = data.teamOf(player.getUUID());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        String key = actions.registerDialogAction((p, tag) ->
                onRename(p, tag.getStringOr(TeamData.Text.DIALOG_NAME_KEY, "")));
        showDialog(player, TeamData.Text.RENAME, TeamData.Text.D_RENAME_BODY, t.name,
                List.of(dialogButton(TeamData.Text.CONFIRM, 0x55FF55, key)));
    }

    /** 「改队伍颜色」对话框：十六个颜色按钮（4×4）+ 取消，没有输入框。 */
    private void showRecolorDialog(ServerPlayer player) {
        TeamData.Team t = data.teamOf(player.getUUID());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        List<ActionButton> actions = new ArrayList<>();
        for (TeamData.TeamColor color : TeamData.TeamColor.values()) {
            actions.add(colorButton(color, (p, tag) -> onRecolor(p, color.key)));
        }
        Dialog d = new MultiActionDialog(common(TeamData.Text.RECOLOR, TeamData.Text.D_RECOLOR_BODY, List.of()),
                actions, Optional.of(cancelButton()), TeamData.DIALOG_COLUMNS);
        player.openDialog(Holder.direct(d));
    }

    /** 一个颜色按钮：前面的色块是那个颜色、字是正常颜色（深色当字色看不清），点了带着输入框里的值回到服务端。 */
    private ActionButton colorButton(TeamData.TeamColor color, BiConsumer<ServerPlayer, CompoundTag> onPicked) {
        MutableComponent label = styled(TeamData.COLOR_SWATCH, color.rgb, true)
                .append(Component.literal(color.label).withStyle(ChatFormatting.BOLD));
        return dialogButton(label, actions.registerDialogAction(onPicked));
    }

    private static ActionButton dialogButton(Component label, String key) {
        CompoundTag additions = new CompoundTag();
        additions.putString("k", key);
        return new ActionButton(new CommonButtonData(label, Optional.empty(),
                CommonButtonData.DEFAULT_WIDTH),
                Optional.of(new CustomAll(ActionFlow.CLICK_DIALOG, Optional.of(additions))));
    }

    private static ActionButton dialogButton(String label, int rgb, String key) {
        CompoundTag additions = new CompoundTag();
        additions.putString("k", key);
        return new ActionButton(new CommonButtonData(styled(label, rgb, true), Optional.empty(),
                CommonButtonData.DEFAULT_WIDTH),
                Optional.of(new CustomAll(ActionFlow.CLICK_DIALOG, Optional.of(additions))));
    }

    /** 带输入框的对话框（创建 / 改名字共用）：标题 + 一句说明 + 输入框 + 按钮四列 + 取消。 */
    private void showDialog(ServerPlayer player, String title, String body, String initial,
                            List<ActionButton> actions) {
        Dialog d = new MultiActionDialog(common(title, body, List.of(nameInput(initial))), actions,
                Optional.of(cancelButton()), TeamData.DIALOG_COLUMNS);
        player.openDialog(Holder.direct(d));
    }

    private static CommonDialogData common(String title, String body, List<Input> inputs) {
        return new CommonDialogData(Component.literal(title), Optional.empty(), true, false, DialogAction.CLOSE,
                List.of(new PlainMessage(Component.literal(body), PlainMessage.DEFAULT_WIDTH)), inputs);
    }

    private static Input nameInput(String initial) {
        return new Input(TeamData.Text.DIALOG_NAME_KEY, new TextInput(PlainMessage.DEFAULT_WIDTH,
                Component.literal(TeamData.Text.DIALOG_NAME_LABEL), true, initial, TeamData.NAME_MAX, Optional.empty()));
    }

    /** 底部那个「取消」：不带动作，点了只关对话框。 */
    private static ActionButton cancelButton() {
        return new ActionButton(new CommonButtonData(Component.literal(TeamData.Text.CANCEL), Optional.empty(),
                CommonButtonData.DEFAULT_WIDTH), Optional.empty());
    }

    private void onCreate(ServerPlayer p, String colorKey, String raw) {
        if (!cfg.enable) {
            return;
        }
        String problem = TeamData.nameProblem(raw);
        if (problem != null) {
            sendFail(p, red(problem));
            showCreateDialog(p);        // 名字不行就让他再输一次，别的什么都不用重填
            return;
        }
        after(p, data.create(p.getUUID(), p.getScoreboardName(), raw, colorKey));
    }

    private void onRename(ServerPlayer p, String raw) {
        if (cfg.enable) {
            after(p, data.rename(p.getUUID(), raw));
        }
    }

    private void onRecolor(ServerPlayer p, String colorKey) {
        if (cfg.enable) {
            after(p, data.recolor(p.getUUID(), colorKey));
        }
    }

    // ------------------------------------------------------------------
    // 结果投递
    // ------------------------------------------------------------------

    /** 一次操作做完：成了就刷新镜像与存盘、把该给的话发出去，再重开该开的那一页。 */
    private void after(ServerPlayer actor, TeamData.Result r) {
        if (r.ok) {
            changed();
        }
        deliver(actor, r);
        if (!r.ok) {
            return;
        }
        if (data.teamOf(actor.getUUID()) == null) {
            sendTeamList(actor, 1);  // 退出、解散之后没有队伍了，回到队伍列表
        } else {
            sendPanel(actor);
        }
    }

    /** 操作者一句话；要单独通知的人一句话；其余在线队员一句通知（不重复发给前者）。 */
    private void deliver(ServerPlayer actor, TeamData.Result r) {
        if (r.ok) {
            successSound.accept(actor);
        } else {
            failSound.accept(actor);
        }
        actor.sendSystemMessage(styled(r.message, r.ok ? 0x55FF55 : 0xFF5555, false));
        if (r.to != null) {
            ServerPlayer x = server.getPlayerList().getPlayer(r.to);
            if (x != null) {
                x.sendSystemMessage(styled(r.toMessage, 0xFFFF55, false));
            }
        }
        if (r.inviter != null) {
            ServerPlayer x = server.getPlayerList().getPlayer(r.inviter);
            if (x != null) {
                x.sendSystemMessage(styled(r.inviterMessage, 0xFFFF55, false));
            }
        }
        if (r.notice != null) {
            for (UUID m : r.audience) {
                if (m.equals(r.to) || m.equals(r.inviter)) {
                    continue;
                }
                ServerPlayer x = server.getPlayerList().getPlayer(m);
                if (x != null) {
                    x.sendSystemMessage(styled(r.notice, 0xFFFF55, false));
                }
            }
        }
    }

    /** 数据变了：换掉给伤害事件看的那份视图、同步记分板镜像、安排存盘。 */
    private void changed() {
        view = data.snapshot();
        syncColors();
        saveData();
    }

    private void refresh() {
        view = data.snapshot();
        syncColors();
    }

    // ------------------------------------------------------------------
    // 队内 PVP
    // ------------------------------------------------------------------

    /** 伤害事件里问一句：是队员打队员、且队内 PVP 关着吗？是就由调用方取消这次伤害。 */
    boolean blocksPvp(ServerPlayer victim, DamageSource source) {
        if (!cfg.enable || source == null || !(source.getEntity() instanceof ServerPlayer attacker)) {
            return false;
        }
        if (!TeamData.blocksPvp(view, victim.getUUID(), attacker.getUUID())) {
            return false;
        }
        noticeBlocked(attacker, victim.getScoreboardName());
        return true;
    }

    /** 提醒攻击者（隔一会儿才提醒第二次）。 */
    private void noticeBlocked(ServerPlayer attacker, String victimName) {
        long now = System.currentTimeMillis();
        Long last = lastNotice.get(attacker.getUUID());
        if (last != null && now - last < NOTICE_INTERVAL_MS) {
            return;
        }
        lastNotice.put(attacker.getUUID(), now);
        attacker.sendSystemMessage(gray(TeamData.pvpBlockedNotice(victimName)));
    }

    // ------------------------------------------------------------------
    // 名字上色（原版队伍镜像）
    // ------------------------------------------------------------------

    /**
     * 把队伍同步到记分板的原版队伍：数据是真相，记分板只是镜像。
     * 开关关着（或功能停用）就把我们建的 {@code nl_*} 全部撤掉。只认领这个前缀，别人的队伍不碰。
     * 原版的条目是玩家名（不是 UUID），所以只镜像记着名字的成员；进服时原版自己会把人放回队伍。
     */
    private void syncColors() {
        Scoreboard sb = board();
        if (sb == null) {
            return;
        }
        if (!cfg.enable || !cfg.nameColor) {
            release(sb);
            return;
        }
        Set<String> wanted = new HashSet<>();
        for (TeamData.Team t : data.list()) {
            String name = VANILLA_PREFIX + t.id;
            wanted.add(name);
            PlayerTeam v = sb.getPlayerTeam(name);
            if (v == null) {
                v = sb.addPlayerTeam(name);
            }
            TeamColor color = TeamColor.byName(t.colorKey);
            v.setColor(Optional.of(color == null ? TeamColor.WHITE : color));
            v.setAllowFriendlyFire(t.pvp);
            Set<String> members = new HashSet<>();
            for (UUID m : t.members) {
                String n = t.names.get(m);
                if (n != null && !n.isBlank()) {
                    members.add(n);
                }
            }
            for (String e : new ArrayList<>(v.getPlayers())) {
                if (!members.contains(e)) {
                    sb.removePlayerFromTeam(e);
                }
            }
            for (String e : members) {
                if (!v.getPlayers().contains(e)) {
                    sb.addPlayerToTeam(e, v);
                }
            }
        }
        for (PlayerTeam v : new ArrayList<>(sb.getPlayerTeams())) {
            if (v.getName().startsWith(VANILLA_PREFIX) && !wanted.contains(v.getName())) {
                sb.removePlayerTeam(v);      // 队伍没了（解散 / 读盘时被丢弃），镜像也撤掉
            }
        }
    }

    /** 撤掉我们建的全部原版队伍（成员的名字恢复原色）。 */
    private static void release(Scoreboard sb) {
        for (PlayerTeam v : new ArrayList<>(sb.getPlayerTeams())) {
            if (v.getName().startsWith(VANILLA_PREFIX)) {
                sb.removePlayerTeam(v);
            }
        }
    }

    private Scoreboard board() {
        return server.getScoreboard();
    }

    // ------------------------------------------------------------------
    // 进出服 / 停服
    // ------------------------------------------------------------------

    /** 进服：记下现在的名字（面板上离线成员显示用；改过名也跟着变，记分板镜像按名字认人）。 */
    void onJoin(ServerPlayer player) {
        if (cfg.enable && data.touch(player.getUUID(), player.getScoreboardName())) {
            changed();
        }
    }

    /** 退服：清掉他的提醒节流记录。 */
    void onQuit(ServerPlayer player) {
        lastNotice.remove(player.getUUID());
    }

    /** 停服：撤掉记分板镜像（不留一服带颜色的名字），清内存。 */
    void clear() {
        Scoreboard sb = board();
        if (sb != null) {
            release(sb);
        }
        lastNotice.clear();
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private boolean isOnline(UUID id) {
        return server.getPlayerList().getPlayer(id) != null;
    }

    private int pageSize() {
        return cfg.pageSize > 0 ? cfg.pageSize : Integer.MAX_VALUE;
    }

    private static int pageCount(int total, int size) {
        return total <= 0 ? 1 : (total - 1) / size + 1;
    }

    /** 翻页与返回：翻不了的那一头不显示按钮。 */
    private void nav(ServerPlayer player, int current, int pages, String backHover,
                     Runnable prev, Runnable next, Runnable back) {
        MutableComponent nav = Component.empty().append(Component.literal(" "));
        if (current > 1) {
            nav.append(button(TeamData.Text.PREV, 0x55FFFF, Component.literal(TeamData.Text.H_PREV), prev))
                    .append(Component.literal(" "));
        }
        if (current > 0 && current < pages) {
            nav.append(button(TeamData.Text.NEXT, 0x55FFFF, Component.literal(TeamData.Text.H_NEXT), next))
                    .append(Component.literal(" "));
        }
        nav.append(button(TeamData.Text.BACK, 0xFF5555, Component.literal(backHover), back));
        player.sendSystemMessage(nav);
    }

    /** 表头一行：标题在正中，两边各一串 ✦（与 MenuFlow 的表头同一个写法）。 */
    private static Component header(String title, int rgb) {
        return Component.literal("✦✦✦✦✦✦✦✦").withStyle(ChatFormatting.DARK_GRAY)
                .append(styled(" " + title + " ", rgb, true))
                .append(Component.literal("✦✦✦✦✦✦✦✦").withStyle(ChatFormatting.DARK_GRAY));
    }

    private static MutableComponent styled(String text, int rgb, boolean bold) {
        MutableComponent c = Component.literal(text).withStyle(style -> style.withColor(TextColor.fromRgb(rgb)));
        return bold ? c.withStyle(ChatFormatting.BOLD) : c;
    }

    private static Component gray(String text) {
        return styled(text, 0xAAAAAA, false);
    }

    private static Component red(String text) {
        return styled(text, 0xFF5555, false);
    }

    /** 没办成的一句话（红字）+ 失败音。走 Result 的那些在 deliver 里响，这里是没进 Result 的两处。 */
    private void sendFail(ServerPlayer player, Component line) {
        failSound.accept(player);
        player.sendSystemMessage(line);
    }

    /** 带一次性点击回调的按钮，悬停显示一段文字（与 MenuFlow 的按钮同一套写法）。 */
    private Component button(String label, int rgb, Component hover, Runnable action) {
        CompoundTag payload = new CompoundTag();
        payload.putString("k", actions.registerMenuAction(action));
        return Component.literal("[ " + label + " ]")
                .withStyle(style -> style
                        .withColor(TextColor.fromRgb(rgb))
                        .withBold(true)
                        .withClickEvent(new ClickEvent.Custom(ActionFlow.CLICK_MENU, Optional.of(payload)))
                        .withHoverEvent(new HoverEvent.ShowText(hover)));
    }
}

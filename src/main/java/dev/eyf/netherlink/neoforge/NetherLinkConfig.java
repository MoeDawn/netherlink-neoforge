package dev.eyf.netherlink.neoforge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * 配置：{@code config/netherlink.json}。
 *
 * <p><b>键名与默认值刻意与 Paper 端（{@code netherlink-plugin}）逐字对齐</b>，
 * 换端时配置可以直接照搬，不必重新理解一遍。
 *
 * <p>⚠️ <b>为什么是 JSON 不是 YAML</b>：Paper 端用 {@code config.yml}
 * （Bukkit 自带 YAML 支持），而 Fabric 侧**既没有 Bukkit 也没有内置 YAML**
 * ——实测 MC 26.3 的 jar 与运行时 classpath 里都没有 snakeyaml。
 * 要读 YAML 就得自带 snakeyaml 并 shade 进 jar，多一个依赖和打包环节，
 * 收益只是「后缀好看」。改用 Fabric 本来就有的 Gson（MC 的依赖里就有），
 * 零新依赖、零打包风险。**格式不同，语义与键名相同。**
 *
 * <p>坏配置一律回退默认值并记 warning，绝不因为配置写错而崩掉服务端；读不懂的文件也不升级（不改看不懂的东西）。
 *
 * <p><b>配置自动升级</b>（2026-12-30）：文件已存在时每次启动都按新版模板核一遍 —— 缺的键补上、新版不认的键删掉、
 * 开头记版号（算法在 ConfigUpgrade，三端相同）；要回写时先把老文件备份成 netherlink.json.bak。与 Paper 端一致。
 */
public final class NetherLinkConfig {

    // ---- 默认值：与 Paper 端逐字对齐 ----
    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 8765;
    /** 整条连接地址；空串 = 没填，按 host / port 连（见 {@code WsAddress}）。 */
    public static final String DEFAULT_URL = "";
    public static final String DEFAULT_TOKEN = "change-me";
    public static final String DEFAULT_SERVER_NAME = "mc";
    public static final String DEFAULT_WAKE_PREFIXES = "ai,助手";
    // ---- 本地菜单（与 Paper 端 config.yml 的 menu-* 键逐字对齐）----
    public static final boolean DEFAULT_MENU_ENABLE = true;
    public static final String DEFAULT_MENU_TRIGGERS = "菜单,menu,メニュー";
    public static final String DEFAULT_MENU_TITLE = "✦ 菜单 ✦";
    public static final String DEFAULT_MENU_ITEM_TP_PLAYER = "传送到玩家";
    public static final String DEFAULT_MENU_ITEM_TP_DEATH = "传送到死亡点";
    public static final String DEFAULT_MENU_ITEM_SHOW = "展示手上的物品";
    public static final String DEFAULT_MENU_ITEM_GIFT = "赠送手上的物品";
    public static final boolean DEFAULT_MENU_GIFT_ENABLE = true;
    public static final long DEFAULT_MENU_COOLDOWN = 3L;
    public static final int DEFAULT_MENU_PLAYER_PAGE_SIZE = 8;
    // ---- 末影箱与菜单音效（与 Paper 端 config.yml 的同名键逐字对齐）----
    public static final String DEFAULT_MENU_ITEM_ENDER_CHEST = "末影箱";
    public static final boolean DEFAULT_MENU_ENDER_CHEST_ENABLE = true;
    public static final String DEFAULT_MENU_SOUND_CLICK = "minecraft:ui.button.click";
    public static final String DEFAULT_MENU_SOUND_SUCCESS = "minecraft:entity.experience_orb.pickup";
    public static final String DEFAULT_MENU_SOUND_FAIL = "minecraft:block.vault.reject_rewarded_player";
    // ---- 领取免费铁砧（整活，默认关；与 Paper 端 config.yml 的同名键逐字对齐）----
    public static final String DEFAULT_MENU_ITEM_ANVIL = "领取免费铁砧";
    public static final boolean DEFAULT_MENU_ANVIL_ENABLE = false;
    public static final long DEFAULT_MENU_ANVIL_COOLDOWN = 120L;
    // ---- 传送到重生点与免费福利（与 Paper 端 config.yml 的同名键逐字对齐）----
    public static final String DEFAULT_MENU_ITEM_TP_RESPAWN = "传送到重生点";
    public static final boolean DEFAULT_MENU_FOOD_ENABLE = false;
    public static final long DEFAULT_MENU_FOOD_COOLDOWN = 120L;
    public static final boolean DEFAULT_MENU_BOW_ENABLE = false;
    public static final long DEFAULT_MENU_BOW_COOLDOWN = 120L;
    public static final boolean DEFAULT_MENU_ARROW_ENABLE = false;
    public static final long DEFAULT_MENU_ARROW_COOLDOWN = 120L;
    public static final boolean DEFAULT_MENU_WEAPON_ENABLE = false;
    public static final long DEFAULT_MENU_WEAPON_COOLDOWN = 120L;
    // ---- 组队（与 Paper 端 config.yml 的 team-* 键逐字对齐；兜底值与 TeamData 里的相同）----
    public static final String DEFAULT_MENU_ITEM_TEAM = "组队";
    public static final boolean DEFAULT_TEAM_ENABLE = true;
    public static final int DEFAULT_TEAM_MAX_SIZE = 20;
    public static final int DEFAULT_TEAM_MAX_TEAMS = 20;
    public static final boolean DEFAULT_TEAM_PVP_DEFAULT = true;
    public static final boolean DEFAULT_TEAM_NAME_COLOR = true;
    public static final String DEFAULT_TEAM_DEFAULT_NAME = "相亲相爱一家人";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public final String host;
    public final int port;
    public final String url;
    public final String token;
    public final String serverName;
    public final String wakePrefixesRaw;
    public final boolean menuEnable;
    public final String menuTriggersRaw;
    public final String menuTitle;
    public final String menuItemTeleportPlayer;
    public final String menuItemTeleportDeath;
    public final String menuItemTeleportRespawn;
    public final String menuItemShowItem;
    public final String menuItemGift;
    public final boolean menuGiftEnable;
    public final long menuCooldownSec;
    public final int menuPlayerPageSize;
    public final String menuItemEnderChest;
    public final boolean menuEnderChestEnable;
    public final String menuSoundClick;
    public final String menuSoundSuccess;
    public final String menuSoundFail;
    public final String menuItemAnvil;
    public final boolean menuAnvilEnable;
    public final long menuAnvilCooldown;
    public final boolean menuFoodEnable;
    public final long menuFoodCooldown;
    public final boolean menuBowEnable;
    public final long menuBowCooldown;
    public final boolean menuArrowEnable;
    public final long menuArrowCooldown;
    public final boolean menuWeaponEnable;
    public final long menuWeaponCooldown;
    public final String menuItemTeam;
    public final boolean teamEnable;
    public final int teamMaxSize;
    public final int teamMaxTeams;
    public final boolean teamPvpDefault;
    public final boolean teamNameColor;
    public final String teamDefaultName;

    private NetherLinkConfig(String host, int port, String url, String token, String serverName,
                             String wakePrefixesRaw, boolean menuEnable, String menuTriggersRaw,
                             String menuTitle, String menuItemTeleportPlayer,
                             String menuItemTeleportDeath, String menuItemTeleportRespawn,
                             String menuItemShowItem,
                             String menuItemGift, boolean menuGiftEnable,
                             long menuCooldownSec, int menuPlayerPageSize,
                             String menuItemEnderChest, boolean menuEnderChestEnable,
                             String menuSoundClick, String menuSoundSuccess, String menuSoundFail,
                             String menuItemAnvil, boolean menuAnvilEnable, long menuAnvilCooldown,
                             boolean menuFoodEnable, long menuFoodCooldown,
                             boolean menuBowEnable, long menuBowCooldown, boolean menuArrowEnable, long menuArrowCooldown,
                             boolean menuWeaponEnable, long menuWeaponCooldown,
                             String menuItemTeam, boolean teamEnable, int teamMaxSize, int teamMaxTeams,
                             boolean teamPvpDefault, boolean teamNameColor, String teamDefaultName) {
        this.host = host;
        this.port = port;
        this.url = url;
        this.token = token;
        this.serverName = serverName;
        this.wakePrefixesRaw = wakePrefixesRaw;
        this.menuEnable = menuEnable;
        this.menuTriggersRaw = menuTriggersRaw;
        this.menuTitle = menuTitle;
        this.menuItemTeleportPlayer = menuItemTeleportPlayer;
        this.menuItemTeleportDeath = menuItemTeleportDeath;
        this.menuItemTeleportRespawn = menuItemTeleportRespawn;
        this.menuItemShowItem = menuItemShowItem;
        this.menuItemGift = menuItemGift;
        this.menuGiftEnable = menuGiftEnable;
        this.menuCooldownSec = menuCooldownSec;
        this.menuPlayerPageSize = menuPlayerPageSize;
        this.menuItemEnderChest = menuItemEnderChest;
        this.menuEnderChestEnable = menuEnderChestEnable;
        this.menuSoundClick = menuSoundClick;
        this.menuSoundSuccess = menuSoundSuccess;
        this.menuSoundFail = menuSoundFail;
        this.menuItemAnvil = menuItemAnvil;
        this.menuAnvilEnable = menuAnvilEnable;
        this.menuAnvilCooldown = menuAnvilCooldown;
        this.menuFoodEnable = menuFoodEnable;
        this.menuFoodCooldown = menuFoodCooldown;
        this.menuBowEnable = menuBowEnable;
        this.menuBowCooldown = menuBowCooldown;
        this.menuArrowEnable = menuArrowEnable;
        this.menuArrowCooldown = menuArrowCooldown;
        this.menuWeaponEnable = menuWeaponEnable;
        this.menuWeaponCooldown = menuWeaponCooldown;
        this.menuItemTeam = menuItemTeam;
        this.teamEnable = teamEnable;
        this.teamMaxSize = teamMaxSize;
        this.teamMaxTeams = teamMaxTeams;
        this.teamPvpDefault = teamPvpDefault;
        this.teamNameColor = teamNameColor;
        this.teamDefaultName = teamDefaultName;
    }

    /**
     * 加载配置；文件不存在时**写出一份带注释说明的默认配置**再返回；已存在就先升级到这一版（{@link #upgrade}）。
     *
     * <p>与 Paper 端的 {@code saveDefaultConfig()} 行为一致：首次运行自动生成，
     * 用户改完重启即可生效。读不懂的文件不升级（不改看不懂的东西），只报错。
     */
    public static NetherLinkConfig load(Path configDir) {
        Path file = configDir.resolve("netherlink.json");
        JsonObject json = null;

        if (Files.exists(file)) {
            try {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                json = JsonParser.parseString(text).getAsJsonObject();
            } catch (Exception e) {
                // ⚠️ 解析失败**不回退到默认值静默运行**——那会让用户以为配置生效了。
                // 明确报错，并继续用默认值把服务端跑起来（不能因为配置文件坏掉就崩服）。
                NetherLinkNeoForge.LOGGER.error(
                        "配置文件解析失败（将使用默认值运行，请检查 {}）: {}",
                        file, e.getMessage());
            }
        } else {
            try {
                write(file, template());
                NetherLinkNeoForge.LOGGER.info("已生成默认配置: {}", file);
            } catch (IOException e) {
                NetherLinkNeoForge.LOGGER.warn("写默认配置失败（将用内存默认值运行）: {}", e.getMessage());
            }
        }
        if (json != null) {
            upgrade(file, json);
        }

        return new NetherLinkConfig(
                str(json, "host", DEFAULT_HOST),
                num(json, "port", DEFAULT_PORT),
                str(json, "url", DEFAULT_URL),
                str(json, "token", DEFAULT_TOKEN),
                str(json, "server-name", DEFAULT_SERVER_NAME),
                str(json, "wake-prefixes", DEFAULT_WAKE_PREFIXES),
                bool(json, "menu-enable", DEFAULT_MENU_ENABLE),
                str(json, "menu-triggers", DEFAULT_MENU_TRIGGERS),
                str(json, "menu-title", DEFAULT_MENU_TITLE),
                str(json, "menu-item-teleport-player", DEFAULT_MENU_ITEM_TP_PLAYER),
                str(json, "menu-item-teleport-death", DEFAULT_MENU_ITEM_TP_DEATH),
                str(json, "menu-item-teleport-respawn", DEFAULT_MENU_ITEM_TP_RESPAWN),
                str(json, "menu-item-show-item", DEFAULT_MENU_ITEM_SHOW),
                str(json, "menu-item-gift", DEFAULT_MENU_ITEM_GIFT),
                bool(json, "menu-gift-enable", DEFAULT_MENU_GIFT_ENABLE),
                num(json, "menu-teleport-cooldown", (int) DEFAULT_MENU_COOLDOWN),
                num(json, "menu-player-page-size", DEFAULT_MENU_PLAYER_PAGE_SIZE),
                str(json, "menu-item-ender-chest", DEFAULT_MENU_ITEM_ENDER_CHEST),
                bool(json, "menu-ender-chest-enable", DEFAULT_MENU_ENDER_CHEST_ENABLE),
                sound(json, "menu-sound-click", DEFAULT_MENU_SOUND_CLICK),
                sound(json, "menu-sound-success", DEFAULT_MENU_SOUND_SUCCESS),
                sound(json, "menu-sound-fail", DEFAULT_MENU_SOUND_FAIL),
                str(json, "menu-item-anvil", DEFAULT_MENU_ITEM_ANVIL),
                bool(json, "menu-anvil-enable", DEFAULT_MENU_ANVIL_ENABLE),
                num(json, "menu-anvil-cooldown", (int) DEFAULT_MENU_ANVIL_COOLDOWN),
                bool(json, "menu-food-enable", DEFAULT_MENU_FOOD_ENABLE),
                num(json, "menu-food-cooldown", (int) DEFAULT_MENU_FOOD_COOLDOWN),
                bool(json, "menu-bow-enable", DEFAULT_MENU_BOW_ENABLE),
                num(json, "menu-bow-cooldown", (int) DEFAULT_MENU_BOW_COOLDOWN),
                bool(json, "menu-arrow-enable", DEFAULT_MENU_ARROW_ENABLE),
                num(json, "menu-arrow-cooldown", (int) DEFAULT_MENU_ARROW_COOLDOWN),
                bool(json, "menu-weapon-enable", DEFAULT_MENU_WEAPON_ENABLE),
                num(json, "menu-weapon-cooldown", (int) DEFAULT_MENU_WEAPON_COOLDOWN),
                str(json, "menu-item-team", DEFAULT_MENU_ITEM_TEAM),
                bool(json, "team-enable", DEFAULT_TEAM_ENABLE),
                num(json, "team-max-size", DEFAULT_TEAM_MAX_SIZE),
                num(json, "team-max-teams", DEFAULT_TEAM_MAX_TEAMS),
                bool(json, "team-pvp-default", DEFAULT_TEAM_PVP_DEFAULT),
                bool(json, "team-name-color", DEFAULT_TEAM_NAME_COLOR),
                str(json, "team-default-name", DEFAULT_TEAM_DEFAULT_NAME)
        );
    }

    /** 新版模板：全部键 + 默认值 + 说明（JSON 不支持注释，说明放在 {@code _comment} 字段里）。首次运行整份写出；升级配置时按它重画。 */
    private static JsonObject template() {
        JsonObject o = new JsonObject();
        o.addProperty("_comment", "NetherLink MC 端配置。键名与默认值与 Paper 端一致。");
        o.addProperty("_comment_version", "config-version 是配置格式版本：插件升级配置时自动改写，不用手改");
        o.addProperty(ConfigUpgrade.VERSION_KEY, ConfigUpgrade.VERSION);
        o.addProperty("host", DEFAULT_HOST);
        o.addProperty("_comment_port", "AstrBot 侧 ws_ports 里的一个端口");
        o.addProperty("port", DEFAULT_PORT);
        o.addProperty("_comment_url", "可选：整条连接地址，填了就不看 host 和 port。面板服只放行 443 时，这里填 wss:// 地址");
        o.addProperty("url", DEFAULT_URL);
        o.addProperty("_comment_token", "必须与 AstrBot 侧的 auth_token 一致");
        o.addProperty("token", DEFAULT_TOKEN);
        o.addProperty("_comment_server_name", "上报名：只用来区分服务器，每台服要不一样，不是显示名。群里的名字、AstrBot 配置里要填的服务器名，都是 AstrBot 侧 ws_ports 里的显示名");
        o.addProperty("server-name", DEFAULT_SERVER_NAME);
        o.addProperty("_comment_wake_prefixes", "游戏内唤醒词，逗号分隔");
        o.addProperty("wake-prefixes", DEFAULT_WAKE_PREFIXES);
        o.addProperty("_comment_menu", "本地菜单（不经 AstrBot）。menu-triggers 是触发词，menu-teleport-cooldown 是共用冷却秒数（0 = 无冷却）");
        o.addProperty("menu-enable", DEFAULT_MENU_ENABLE);
        o.addProperty("menu-triggers", DEFAULT_MENU_TRIGGERS);
        o.addProperty("menu-title", DEFAULT_MENU_TITLE);
        o.addProperty("menu-item-teleport-player", DEFAULT_MENU_ITEM_TP_PLAYER);
        o.addProperty("menu-item-teleport-death", DEFAULT_MENU_ITEM_TP_DEATH);
        o.addProperty("menu-item-teleport-respawn", DEFAULT_MENU_ITEM_TP_RESPAWN);
        o.addProperty("menu-item-show-item", DEFAULT_MENU_ITEM_SHOW);
        o.addProperty("menu-item-gift", DEFAULT_MENU_ITEM_GIFT);
        o.addProperty("menu-gift-enable", DEFAULT_MENU_GIFT_ENABLE);
        o.addProperty("menu-teleport-cooldown", DEFAULT_MENU_COOLDOWN);
        o.addProperty("_comment_menu_page_size", "玩家列表每页几人，0 = 不分页");
        o.addProperty("menu-player-page-size", DEFAULT_MENU_PLAYER_PAGE_SIZE);
        o.addProperty("_comment_ender_chest", "「功能」页里「末影箱」那一项：menu-item-ender-chest 是名字，menu-ender-chest-enable 关掉就不显示");
        o.addProperty("menu-item-ender-chest", DEFAULT_MENU_ITEM_ENDER_CHEST);
        o.addProperty("menu-ender-chest-enable", DEFAULT_MENU_ENDER_CHEST_ENABLE);
        o.addProperty("_comment_sounds", "三个音效：点按钮 / 办成了 / 没办成。填声音 ID 或 Paper 那种大写名，填空 = 不响");
        o.addProperty("menu-sound-click", DEFAULT_MENU_SOUND_CLICK);
        o.addProperty("menu-sound-success", DEFAULT_MENU_SOUND_SUCCESS);
        o.addProperty("menu-sound-fail", DEFAULT_MENU_SOUND_FAIL);
        o.addProperty("_comment_anvil", "领取免费铁砧（整活）：menu-anvil-enable 打开后「福利」页里多一项");
        o.addProperty("menu-item-anvil", DEFAULT_MENU_ITEM_ANVIL);
        o.addProperty("menu-anvil-enable", DEFAULT_MENU_ANVIL_ENABLE);
        o.addProperty("_comment_anvil_cooldown", "menu-anvil-cooldown 是冷却秒数，0 = 无冷却");
        o.addProperty("menu-anvil-cooldown", DEFAULT_MENU_ANVIL_COOLDOWN);
        o.addProperty("_comment_welfare_items", "「福利」页里的免费福利，默认关；打开后那一页里多一项。menu-*-cooldown 是冷却秒数，0 = 无冷却");
        o.addProperty("menu-food-enable", DEFAULT_MENU_FOOD_ENABLE);
        o.addProperty("menu-food-cooldown", DEFAULT_MENU_FOOD_COOLDOWN);
        o.addProperty("menu-bow-enable", DEFAULT_MENU_BOW_ENABLE);
        o.addProperty("menu-bow-cooldown", DEFAULT_MENU_BOW_COOLDOWN);
        o.addProperty("menu-arrow-enable", DEFAULT_MENU_ARROW_ENABLE);
        o.addProperty("menu-arrow-cooldown", DEFAULT_MENU_ARROW_COOLDOWN);
        o.addProperty("menu-weapon-enable", DEFAULT_MENU_WEAPON_ENABLE);
        o.addProperty("menu-weapon-cooldown", DEFAULT_MENU_WEAPON_COOLDOWN);
        o.addProperty("_comment_team", "组队（本地菜单，不经 AstrBot）。team-max-size 每队人数上限，team-max-teams 全服队伍数上限");
        o.addProperty("menu-item-team", DEFAULT_MENU_ITEM_TEAM);
        o.addProperty("team-enable", DEFAULT_TEAM_ENABLE);
        o.addProperty("team-max-size", DEFAULT_TEAM_MAX_SIZE);
        o.addProperty("team-max-teams", DEFAULT_TEAM_MAX_TEAMS);
        o.addProperty("_comment_team_pvp", "team-pvp-default 新队伍默认能不能打队友；team-name-color 给同队玩家的名字上色");
        o.addProperty("team-pvp-default", DEFAULT_TEAM_PVP_DEFAULT);
        o.addProperty("team-name-color", DEFAULT_TEAM_NAME_COLOR);
        o.addProperty("team-default-name", DEFAULT_TEAM_DEFAULT_NAME);
        return o;
    }

    /** 把一份配置写成文件（带缩进，末尾换行）。 */
    private static void write(Path file, JsonObject o) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, GSON.toJson(o) + "\n", StandardCharsets.UTF_8);
    }

    /**
     * 老配置升级到这一版（算法在 ConfigUpgrade，三端相同）：缺的键补上、新版不认的键删掉、记版号。
     * 要回写时先把老文件备份成 netherlink.json.bak；文件已经是这一版就一个字不写。
     */
    private static void upgrade(Path file, JsonObject json) {
        JsonObject out = template();
        Map<String, Object> defaults = new LinkedHashMap<>();
        Map<String, Object> existing = new LinkedHashMap<>();
        for (String key : out.keySet()) {
            if (isSetting(key)) {
                defaults.put(key, out.get(key));
            }
        }
        for (String key : json.keySet()) {
            // 值为 null 当作没有（读的时候也是回退默认值）
            if (isSetting(key) && !json.get(key).isJsonNull()) {
                existing.put(key, json.get(key));
            }
        }
        ConfigUpgrade.Result r = ConfigUpgrade.plan(defaults, existing);
        if (r.from > ConfigUpgrade.VERSION) {
            NetherLinkNeoForge.LOGGER.warn("配置文件是第 {} 版，比插件（第 {} 版）新：没有改它，多出来的键留给新版用",
                    r.from, ConfigUpgrade.VERSION);
            return;
        }
        if (!r.write) {
            return;
        }
        try {
            Path backup = file.resolveSibling(file.getFileName() + ".bak");
            Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
            for (Map.Entry<String, Object> e : r.merged.entrySet()) {
                out.add(e.getKey(), (JsonElement) e.getValue());   // 版号紧跟在说明后面（模板里的位置）
            }
            write(file, out);
            NetherLinkNeoForge.LOGGER.info("配置已升级（{}）。原文件备份在 {}", r.describe(), backup);
        } catch (IOException e) {
            NetherLinkNeoForge.LOGGER.warn("升级配置失败（按原文件继续）: {}", e.getMessage());
        }
    }

    /** 注释字段（{@code _comment} 开头）和版号不算配置项：升级时既不补也不删。 */
    private static boolean isSetting(String key) {
        return !key.startsWith("_comment") && !ConfigUpgrade.VERSION_KEY.equals(key);
    }

    /** 音效键：和 str 一样，但空串不回退默认值 —— 填空就是「不响」。认不出的值由 MenuFlow 安静地换成默认值。 */
    private static String sound(JsonObject o, String key, String def) {
        if (o == null || !o.has(key)) {
            return def;
        }
        try {
            return o.get(key).getAsString();
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("配置项 {} 类型不对，已回退默认值", key);
            return def;
        }
    }

    private static String str(JsonObject o, String key, String def) {
        if (o == null || !o.has(key)) {
            return def;
        }
        try {
            String v = o.get(key).getAsString();
            // 空串回退默认值——与 AstrBot 插件侧的「空串回退默认值」口径一致
            return v.isBlank() ? def : v;
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("配置项 {} 类型不对，已回退默认值", key);
            return def;
        }
    }

    private static boolean bool(JsonObject o, String key, boolean def) {
        if (o == null || !o.has(key)) {
            return def;
        }
        try {
            return o.get(key).getAsBoolean();
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("配置项 {} 不是布尔，已回退默认值 {}", key, def);
            return def;
        }
    }

    private static int num(JsonObject o, String key, int def) {
        if (o == null || !o.has(key)) {
            return def;
        }
        try {
            return o.get(key).getAsInt();
        } catch (Exception e) {
            NetherLinkNeoForge.LOGGER.warn("配置项 {} 不是数字，已回退默认值 {}", key, def);
            return def;
        }
    }
}

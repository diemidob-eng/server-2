package dev.corehud;

import io.papermc.paper.scoreboard.numbers.NumberFormat;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.OfflinePlayer;
import org.bukkit.Statistic;
import org.bukkit.advancement.Advancement;
import org.bukkit.advancement.AdvancementDisplay;
import org.bukkit.advancement.AdvancementDisplayType;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.io.File;
import java.io.IOException;
import java.util.*;

public class CoreHud extends JavaPlugin implements Listener {

    private static final int LINES = 10;

    private final Map<UUID, Long> balances = new HashMap<>();
    private final Map<UUID, Scoreboard> boards = new HashMap<>();
    private final Map<UUID, Integer> advCount = new HashMap<>();
    private final Map<UUID, Long> signCooldown = new HashMap<>();
    private int totalAdvancements = 0;

    private File dataFile;
    private YamlConfiguration data;

    private static Component comp(String legacy) {
        return LegacyComponentSerializer.legacySection().deserialize(legacy);
    }

    private static String plain(Component c) {
        return c == null ? "" : PlainTextComponentSerializer.plainText().serialize(c);
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "balances.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);
        for (String key : data.getKeys(false)) {
            try {
                balances.put(UUID.fromString(key), data.getLong(key));
            } catch (IllegalArgumentException ignored) {
            }
        }

        Iterator<Advancement> it = Bukkit.advancementIterator();
        while (it.hasNext()) {
            if (!isRecipe(it.next())) totalAdvancements++;
        }

        Bukkit.getPluginManager().registerEvents(this, this);

        // Refresh sidebar every second. It also re-applies our scoreboard if
        // anything replaced it, so players can't get rid of it.
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                try {
                    updateBoard(p);
                } catch (Exception ex) {
                    getLogger().warning("Sidebar update failed for " + p.getName() + ": " + ex);
                }
            }
        }, 20L, 20L);
        getLogger().info("CoreHud enabled - HOLLOW SMP sidebar active.");

        // Autosave every 5 minutes
        Bukkit.getScheduler().runTaskTimer(this, this::saveData, 6000L, 6000L);

        for (Player p : Bukkit.getOnlinePlayers()) initPlayer(p);
    }

    @Override
    public void onDisable() {
        saveData();
    }

    private void saveData() {
        for (Map.Entry<UUID, Long> e : balances.entrySet()) {
            data.set(e.getKey().toString(), e.getValue());
        }
        try {
            data.save(dataFile);
        } catch (IOException ex) {
            getLogger().warning("Could not save balances: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ economy

    public long getBalance(UUID id) {
        return balances.getOrDefault(id, getConfig().getLong("starting-balance", 0L));
    }

    public void setBalance(UUID id, long amount) {
        balances.put(id, Math.max(0, amount));
    }

    public String money(long amount) {
        return getConfig().getString("currency-symbol", "$") + String.format("%,d", amount);
    }

    private boolean transfer(Player from, UUID toId, String toName, long amount) {
        if (amount <= 0) {
            from.sendMessage(ChatColor.RED + "Amount must be greater than 0.");
            return false;
        }
        if (toId.equals(from.getUniqueId())) {
            from.sendMessage(ChatColor.RED + "You can't pay yourself.");
            return false;
        }
        if (getBalance(from.getUniqueId()) < amount) {
            from.sendMessage(ChatColor.RED + "You don't have enough money (" + money(getBalance(from.getUniqueId())) + ").");
            return false;
        }
        setBalance(from.getUniqueId(), getBalance(from.getUniqueId()) - amount);
        setBalance(toId, getBalance(toId) + amount);
        from.sendMessage(ChatColor.GREEN + "You sent " + ChatColor.GOLD + money(amount) + ChatColor.GREEN + " to " + toName + ".");
        Player target = Bukkit.getPlayer(toId);
        if (target != null) {
            target.sendMessage(ChatColor.GREEN + "You received " + ChatColor.GOLD + money(amount) + ChatColor.GREEN + " from " + from.getName() + ".");
        }
        return true;
    }

    private UUID findPlayerId(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online.getUniqueId();
        for (OfflinePlayer op : Bukkit.getOfflinePlayers()) {
            if (op.getName() != null && op.getName().equalsIgnoreCase(name)) return op.getUniqueId();
        }
        return null;
    }

    private String findPlayerName(UUID id) {
        OfflinePlayer op = Bukkit.getOfflinePlayer(id);
        return op.getName() != null ? op.getName() : id.toString();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (cmd.getName().equalsIgnoreCase("balance")) {
            UUID id;
            String name;
            if (args.length >= 1) {
                id = findPlayerId(args[0]);
                if (id == null) {
                    sender.sendMessage(ChatColor.RED + "Unknown player.");
                    return true;
                }
                name = findPlayerName(id);
            } else if (sender instanceof Player p) {
                id = p.getUniqueId();
                name = p.getName();
            } else {
                sender.sendMessage("Specify a player.");
                return true;
            }
            sender.sendMessage(ChatColor.YELLOW + name + "'s balance: " + ChatColor.GOLD + money(getBalance(id)));
            return true;
        }

        if (cmd.getName().equalsIgnoreCase("pay")) {
            if (!(sender instanceof Player p)) {
                sender.sendMessage("Players only.");
                return true;
            }
            if (args.length < 2) {
                p.sendMessage(ChatColor.RED + "Usage: /pay <player> <amount>");
                return true;
            }
            UUID id = findPlayerId(args[0]);
            if (id == null) {
                p.sendMessage(ChatColor.RED + "Unknown player.");
                return true;
            }
            long amount;
            try {
                amount = Long.parseLong(args[1]);
            } catch (NumberFormatException ex) {
                p.sendMessage(ChatColor.RED + "Invalid amount.");
                return true;
            }
            transfer(p, id, findPlayerName(id), amount);
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ advancements -> money

    private boolean isRecipe(Advancement a) {
        return a.getKey().getKey().startsWith("recipes/");
    }

    private long rewardFor(Advancement a) {
        AdvancementDisplay d = a.getDisplay();
        if (d == null) return 0;
        String key = a.getKey().toString();

        ConfigurationSection overrides = getConfig().getConfigurationSection("rewards.overrides");
        if (overrides != null && overrides.contains(key)) return overrides.getLong(key);

        AdvancementDisplayType type = d.getType();
        return switch (type) {
            case TASK -> getConfig().getLong("rewards.task", 50);
            case GOAL -> getConfig().getLong("rewards.goal", 150);
            case CHALLENGE -> getConfig().getLong("rewards.challenge", 500);
        };
    }

    @EventHandler
    public void onAdvancement(PlayerAdvancementDoneEvent e) {
        Advancement a = e.getAdvancement();
        if (isRecipe(a) || a.getKey().getKey().endsWith("/root")) return;

        Player p = e.getPlayer();
        advCount.put(p.getUniqueId(), countDone(p));

        long reward = rewardFor(a);
        if (reward <= 0) return;

        setBalance(p.getUniqueId(), getBalance(p.getUniqueId()) + reward);
        p.sendMessage(ChatColor.GREEN + "Advancement reward: " + ChatColor.GOLD + "+" + money(reward));
    }

    private int countDone(Player p) {
        int n = 0;
        Iterator<Advancement> it = Bukkit.advancementIterator();
        while (it.hasNext()) {
            Advancement a = it.next();
            if (!isRecipe(a) && p.getAdvancementProgress(a).isDone()) n++;
        }
        return n;
    }

    // ------------------------------------------------------------------ sidebar

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        initPlayer(e.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        boards.remove(id);
        advCount.remove(id);
        signCooldown.remove(id);
        saveData();
    }

    private void initPlayer(Player p) {
        advCount.put(p.getUniqueId(), countDone(p));
        updateBoard(p);
    }

    private Scoreboard createBoard() {
        Scoreboard sb = Bukkit.getScoreboardManager().getNewScoreboard();
        Objective obj = sb.registerNewObjective("corehud", Criteria.DUMMY,
                comp(ChatColor.WHITE + "" + ChatColor.BOLD + getConfig().getString("sidebar-title", "HOLLOW SMP")));
        obj.setDisplaySlot(DisplaySlot.SIDEBAR);
        obj.numberFormat(NumberFormat.blank()); // hide the red score numbers
        for (int i = 0; i < LINES; i++) {
            String entry = ChatColor.values()[i] + "" + ChatColor.RESET;
            Team t = sb.registerNewTeam("l" + i);
            t.addEntry(entry);
            obj.getScore(entry).setScore(LINES - i);
        }
        return sb;
    }

    private String formatTime(long seconds) {
        long h = seconds / 3600;
        long m = (seconds % 3600) / 60;
        return h + "h " + m + "m";
    }

    private void updateBoard(Player p) {
        Scoreboard sb = boards.computeIfAbsent(p.getUniqueId(), k -> createBoard());
        if (p.getScoreboard() != sb) p.setScoreboard(sb);

        long playSeconds = p.getStatistic(Statistic.PLAY_ONE_MINUTE) / 20L;

        String sep = ChatColor.DARK_GRAY + "━━━━━━━━━━━━━━";
        String[] lines = {
                sep,
                ChatColor.WHITE + "Player: " + ChatColor.GRAY + p.getName(),
                ChatColor.WHITE + "Money: " + ChatColor.GRAY + money(getBalance(p.getUniqueId())),
                ChatColor.WHITE + "Playtime: " + ChatColor.GRAY + formatTime(playSeconds),
                ChatColor.WHITE + "Deaths: " + ChatColor.GRAY + p.getStatistic(Statistic.DEATHS),
                ChatColor.WHITE + "Mob kills: " + ChatColor.GRAY + p.getStatistic(Statistic.MOB_KILLS),
                ChatColor.WHITE + "Player kills: " + ChatColor.GRAY + p.getStatistic(Statistic.PLAYER_KILLS),
                ChatColor.WHITE + "Advancements: " + ChatColor.GRAY + advCount.getOrDefault(p.getUniqueId(), 0) + "/" + totalAdvancements,
                ChatColor.WHITE + "Ping: " + ChatColor.GRAY + p.getPing() + "ms",
                sep
        };
        for (int i = 0; i < LINES; i++) {
            Team t = sb.getTeam("l" + i);
            if (t != null) t.prefix(comp(lines[i]));
        }
    }

    // ------------------------------------------------------------------ pay signs
    // Sign layout:  [Shop] / PlayerName (empty = you) / price / item note (optional)

    private String strip(String s) {
        return s == null ? "" : ChatColor.stripColor(s).trim();
    }

    private boolean isShopTag(String line) {
        String t = strip(line);
        return t.equalsIgnoreCase("[shop]") || t.equalsIgnoreCase("[pay]");
    }

    @EventHandler
    public void onSignChange(SignChangeEvent e) {
        if (!isShopTag(plain(e.line(0)))) return;

        Player p = e.getPlayer();
        if (!p.hasPermission("corehud.sign.create")) {
            p.sendMessage(ChatColor.RED + "You can't create pay signs.");
            e.setCancelled(true);
            return;
        }

        String nameLine = strip(plain(e.line(1)));
        if (nameLine.isEmpty()) nameLine = p.getName(); // empty = the shop owner (you)
        UUID target = findPlayerId(nameLine);
        if (target == null) {
            p.sendMessage(ChatColor.RED + "Line 2 must be a valid player name.");
            e.setCancelled(true);
            return;
        }

        long amount = getConfig().getLong("default-sign-amount", 100);
        String third = strip(plain(e.line(2))).replace(getConfig().getString("currency-symbol", "$"), "");
        if (!third.isEmpty()) {
            try {
                amount = Long.parseLong(third);
            } catch (NumberFormatException ex) {
                p.sendMessage(ChatColor.RED + "Line 3 must be a number (or empty).");
                e.setCancelled(true);
                return;
            }
        }
        if (amount <= 0) {
            p.sendMessage(ChatColor.RED + "Amount must be above 0.");
            e.setCancelled(true);
            return;
        }

        String note = strip(plain(e.line(3))); // free text, e.g. "1 Diamond"
        e.line(0, comp(ChatColor.DARK_GRAY + "[Shop]"));
        e.line(1, comp(findPlayerName(target)));
        e.line(2, comp(ChatColor.BOLD + money(amount)));
        e.line(3, comp(note.isEmpty() ? ChatColor.GRAY + "Click to pay" : note));
        p.sendMessage(ChatColor.WHITE + "Shop sign created. Buyers who click it pay " + money(amount) + " to " + findPlayerName(target) + ".");
    }

    @EventHandler
    public void onSignClick(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Block b = e.getClickedBlock();
        if (b == null || !(b.getState() instanceof Sign sign)) return;

        String[] lines = null;
        for (Side side : Side.values()) {
            String[] l = new String[4];
            List<Component> sideLines = sign.getSide(side).lines();
            for (int i = 0; i < 4; i++) l[i] = plain(sideLines.get(i));
            if (isShopTag(l[0])) {
                lines = l;
                break;
            }
        }
        if (lines == null) return;

        e.setCancelled(true); // don't open the sign editor
        Player p = e.getPlayer();

        long now = System.currentTimeMillis();
        if (now - signCooldown.getOrDefault(p.getUniqueId(), 0L) < 1000) return;
        signCooldown.put(p.getUniqueId(), now);

        String name = strip(lines[1]);
        UUID target = findPlayerId(name);
        if (target == null) {
            p.sendMessage(ChatColor.RED + "That player no longer exists.");
            return;
        }

        long amount;
        try {
            amount = Long.parseLong(strip(lines[2]).replace(getConfig().getString("currency-symbol", "$"), "").replace(",", ""));
        } catch (NumberFormatException ex) {
            p.sendMessage(ChatColor.RED + "This sign has an invalid amount.");
            return;
        }
        transfer(p, target, findPlayerName(target), amount);
    }
}

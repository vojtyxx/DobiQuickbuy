package cz.dobismp.quickbuy;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionData;
import org.bukkit.potion.PotionType;

import java.io.File;
import java.io.IOException;
import java.text.DecimalFormat;
import java.util.*;

public class QuickBuyPlugin extends JavaPlugin implements CommandExecutor, Listener {

    private Economy econ = null;
    private File pricesFile;
    private FileConfiguration pricesConfig;
    private File playersFile;
    private FileConfiguration playersConfig;

    private final Map<Material, Double> itemPrices = new EnumMap<>(Material.class);
    private final List<ShopEntry> catalogEntries = new ArrayList<>();
    private final Map<String, ShopEntry> entryLookup = new HashMap<>();
    private final Map<UUID, ShopSession> sessions = new HashMap<>();
    private final DecimalFormat moneyFormat = new DecimalFormat("#,###");

    private static final Set<String> BANNED_EXACT = Set.of(
            "AIR", "CAVE_AIR", "VOID_AIR", "BEDROCK", "BARRIER", "LIGHT",
            "STRUCTURE_VOID", "STRUCTURE_BLOCK", "JIGSAW", "COMMAND_BLOCK",
            "CHAIN_COMMAND_BLOCK", "REPEATING_COMMAND_BLOCK", "COMMAND_BLOCK_MINECART",
            "DEBUG_STICK", "KNOWLEDGE_BOOK", "DRAGON_EGG", "SPAWNER", "TRIAL_SPAWNER",
            "END_PORTAL_FRAME", "END_PORTAL", "NETHER_PORTAL", "END_GATEWAY",
            "REINFORCED_DEEPSLATE", "BUDDING_AMETHYST", "PETRIFIED_OAK_SLAB",
            "PLAYER_HEAD", "FILLED_MAP", "WRITTEN_BOOK", "ENCHANTED_BOOK",
            "POTION", "SPLASH_POTION", "LINGERING_POTION", "TIPPED_ARROW",
            "FIREWORK_ROCKET", "FIREWORK_STAR", "SUSPICIOUS_STEW", "OMINOUS_BOTTLE"
    );

    public static class ShopEntry {
        final String id;
        final String displayName;
        final ItemStack template;
        final double price;
        final boolean stackable;
        final boolean enchantable;

        ShopEntry(String id, String displayName, ItemStack template, double price, boolean stackable, boolean enchantable) {
            this.id = id;
            this.displayName = displayName;
            this.template = template;
            this.price = price;
            this.stackable = stackable;
            this.enchantable = enchantable;
        }
    }

    private enum ChatMode {
        NONE, BUY_AMOUNT, SEARCH_QUERY
    }

    private static class ShopSession {
        int catalogPage = 0;
        int targetSlot = -1;
        String searchQuery = "";
        boolean deleteMode = false;
        ChatMode chatMode = ChatMode.NONE;
        ShopEntry pendingEntry = null;
        final Map<Enchantment, Integer> selectedEnchants = new LinkedHashMap<>();
    }

    @Override
    public void onEnable() {
        if (!setupEconomy()) {
            getLogger().severe("Vault or Economy plugin not found! Disabling DobiQuickBuy.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        setupFiles();
        getCommand("shop").setExecutor(this);
        getCommand("sell").setExecutor(this);
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("DobiQuickBuy v2 enabled with " + catalogEntries.size() + " items, books & potions!");
    }

    private boolean setupEconomy() {
        if (getServer().getPluginManager().getPlugin("Vault") == null) return false;
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) return false;
        econ = rsp.getProvider();
        return econ != null;
    }

    private void setupFiles() {
        getDataFolder().mkdirs();

        playersFile = new File(getDataFolder(), "players.yml");
        if (!playersFile.exists()) {
            try {
                playersFile.createNewFile();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        playersConfig = YamlConfiguration.loadConfiguration(playersFile);

        itemPrices.clear();
        catalogEntries.clear();
        entryLookup.clear();

        pricesFile = new File(getDataFolder(), "shop_prices_v2.yml");
        if (!pricesFile.exists()) {
            try {
                pricesFile.createNewFile();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        pricesConfig = YamlConfiguration.loadConfiguration(pricesFile);
        boolean modified = false;

        for (Material mat : Material.values()) {
            if (!mat.isItem() || isBanned(mat)) continue;

            double price;
            if (pricesConfig.contains("prices." + mat.name())) {
                price = pricesConfig.getDouble("prices." + mat.name());
            } else {
                price = calculateBalancedPrice(mat);
                pricesConfig.set("prices." + mat.name(), price);
                modified = true;
            }

            if (price > 0) {
                itemPrices.put(mat, price);
                boolean stackable = mat.getMaxStackSize() > 1;
                boolean enchantable = !stackable && !getAvailableEnchants(mat).isEmpty();
                ShopEntry entry = new ShopEntry(mat.name(), formatMaterialName(mat), new ItemStack(mat, 1), price, stackable, enchantable);
                catalogEntries.add(entry);
                entryLookup.put(entry.id, entry);
            }
        }

        for (Enchantment ench : Enchantment.values()) {
            if (ench == null || ench.isCursed()) continue;
            for (int lvl = 1; lvl <= ench.getMaxLevel(); lvl++) {
                String id = "BOOK_" + ench.getKey().getKey().toUpperCase() + "_" + lvl;
                String name = "Enchanted Book (" + formatEnchantName(ench) + " " + toRoman(lvl) + ")";
                double price = getEnchantPricePerLevel(ench) * lvl * 1.4;

                ItemStack book = new ItemStack(Material.ENCHANTED_BOOK, 1);
                EnchantmentStorageMeta meta = (EnchantmentStorageMeta) book.getItemMeta();
                meta.addStoredEnchant(ench, lvl, true);
                book.setItemMeta(meta);

                ShopEntry entry = new ShopEntry(id, name, book, Math.round(price), false, false);
                catalogEntries.add(entry);
                entryLookup.put(id, entry);
            }
        }

        addPotionEntry("POTION_STRENGTH_2", "Potion of Strength II", Material.POTION, PotionType.STRENGTH, false, true, 25000);
        addPotionEntry("SPLASH_STRENGTH_2", "Splash Potion of Strength II", Material.SPLASH_POTION, PotionType.STRENGTH, false, true, 30000);
        addPotionEntry("POTION_SPEED_2", "Potion of Swiftness II", Material.POTION, PotionType.SPEED, false, true, 20000);
        addPotionEntry("SPLASH_SPEED_2", "Splash Potion of Swiftness II", Material.SPLASH_POTION, PotionType.SPEED, false, true, 25000);
        addPotionEntry("SPLASH_HEALING_2", "Splash Potion of Healing II", Material.SPLASH_POTION, PotionType.INSTANT_HEAL, false, true, 18000);
        addPotionEntry("POTION_FIRE_RES", "Potion of Fire Resistance (8:00)", Material.POTION, PotionType.FIRE_RESISTANCE, true, false, 15000);
        addPotionEntry("SPLASH_FIRE_RES", "Splash Potion of Fire Resistance", Material.SPLASH_POTION, PotionType.FIRE_RESISTANCE, true, false, 18000);
        addPotionEntry("POTION_REGEN_2", "Potion of Regeneration II", Material.POTION, PotionType.REGEN, false, true, 28000);
        addPotionEntry("POTION_INVIS", "Potion of Invisibility (8:00)", Material.POTION, PotionType.INVISIBILITY, true, false, 22000);
        addPotionEntry("POTION_NIGHT_VISION", "Potion of Night Vision (8:00)", Material.POTION, PotionType.NIGHT_VISION, true, false, 10000);
        addPotionEntry("POTION_WATER_BREATH", "Potion of Water Breathing (8:00)", Material.POTION, PotionType.WATER_BREATHING, true, false, 10000);
        addPotionEntry("POTION_TURTLE_2", "Potion of the Turtle Master II", Material.POTION, PotionType.TURTLE_MASTER, false, true, 45000);
        addPotionEntry("SPLASH_TURTLE_2", "Splash Potion of the Turtle Master II", Material.SPLASH_POTION, PotionType.TURTLE_MASTER, false, true, 50000);

        if (modified) {
            savePrices();
        }
    }

    private void addPotionEntry(String id, String name, Material mat, PotionType type, boolean extended, boolean upgraded, double price) {
        ItemStack pot = new ItemStack(mat, 1);
        PotionMeta meta = (PotionMeta) pot.getItemMeta();
        meta.setBasePotionData(new PotionData(type, extended, upgraded));
        pot.setItemMeta(meta);

        ShopEntry entry = new ShopEntry(id, name, pot, price, false, false);
        catalogEntries.add(entry);
        entryLookup.put(id, entry);
    }

    private void savePrices() {
        try {
            pricesConfig.save(pricesFile);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private void savePlayers() {
        try {
            playersConfig.save(playersFile);
} catch (IOException e) {
e.printStackTrace();
}
}
private ShopEntry getPlayerSlotEntry(UUID uuid, int slot) {
String id = playersConfig.getString(uuid + ".slots." + slot);
if (id == null || id.isEmpty()) return null;
return entryLookup.get(id);
}
private void setPlayerSlotEntry(UUID uuid, int slot, String entryId) {
playersConfig.set(uuid + ".slots." + slot, entryId);
savePlayers();
}
private int findFirstFreeSlot(UUID uuid) {
for (int i = 0; i < 45; i++) {
if (getPlayerSlotEntry(uuid, i) == null) return i;
}
return -1;
}
    private boolean isBanned(Material mat) {
        String name = mat.name();
        if (BANNED_EXACT.contains(name)) return true;
        if (name.endsWith("_SPAWN_EGG")) return true;
        if (name.contains("COMMAND") || name.contains("STRUCTURE") || name.contains("JIGSAW")) return true;
        if (name.startsWith("INFESTED_") || name.startsWith("POTTED_") || name.startsWith("WALL_")) return true;
        if (name.contains("PORTAL") || name.contains("GATEWAY") || name.contains("CANDLE_CAKE")) return true;
        if (name.endsWith("_HEAD") || name.endsWith("_SKULL")) {
            return !name.equals("WITHER_SKELETON_SKULL") && !name.equals("SKELETON_SKULL");
        }
        return false;
    }

    private double calculateBalancedPrice(Material mat) {
        String n = mat.name();

        if (n.equals("DIAMOND_HELMET")) return 85000;
        if (n.equals("DIAMOND_CHESTPLATE")) return 140000;
        if (n.equals("DIAMOND_LEGGINGS")) return 120000;
        if (n.equals("DIAMOND_BOOTS")) return 75000;
        if (n.equals("DIAMOND_SWORD")) return 65000;
        if (n.equals("DIAMOND_AXE")) return 75000;
        if (n.equals("DIAMOND_PICKAXE")) return 75000;
        if (n.equals("DIAMOND_SHOVEL")) return 40000;
        if (n.equals("DIAMOND_HOE")) return 40000;

        if (n.equals("NETHERITE_INGOT")) return 2400000;
        if (n.equals("NETHERITE_SCRAP")) return 550000;
        if (n.equals("ANCIENT_DEBRIS")) return 500000;
        if (n.equals("NETHERITE_UPGRADE_SMITHING_TEMPLATE")) return 1200000;
        if (n.equals("NETHERITE_HELMET")) return 3200000;
        if (n.equals("NETHERITE_CHESTPLATE")) return 3800000;
        if (n.equals("NETHERITE_LEGGINGS")) return 3500000;
        if (n.equals("NETHERITE_BOOTS")) return 3000000;
        if (n.startsWith("NETHERITE_")) return 2900000;

        if (n.equals("END_CRYSTAL")) return 22000;
        if (n.equals("OBSIDIAN")) return 2000;
        if (n.equals("CRYING_OBSIDIAN")) return 5000;
        if (n.equals("RESPAWN_ANCHOR")) return 55000;
        if (n.equals("GLOWSTONE")) return 1500;
        if (n.equals("TOTEM_OF_UNDYING")) return 320000;
        if (n.equals("ENDER_PEARL")) return 1800;
        if (n.equals("EXPERIENCE_BOTTLE")) return 1200;
        if (n.equals("COBWEB")) return 4000;

        if (n.equals("ELYTRA")) return 6500000;
        if (n.equals("BEACON")) return 4500000;
        if (n.equals("NETHER_STAR")) return 4000000;
        if (n.equals("TRIDENT")) return 1500000;
        if (n.equals("MACE")) return 7500000;
        if (n.equals("SHULKER_BOX") || n.endsWith("_SHULKER_BOX")) return 220000;
        if (n.equals("SHULKER_SHELL")) return 100000;
        if (n.equals("WITHER_SKELETON_SKULL")) return 1100000;

        if (n.equals("ENCHANTED_GOLDEN_APPLE")) return 1400000;
        if (n.equals("GOLDEN_APPLE")) return 18000;
        if (n.equals("GOLDEN_CARROT")) return 1200;
        if (n.equals("COOKED_BEEF") || n.equals("COOKED_PORKCHOP")) return 600;
        if (n.equals("CHORUS_FRUIT")) return 1500;

        if (n.equals("DIAMOND")) return 40000;
        if (n.equals("DIAMOND_BLOCK")) return 360000;
        if (n.equals("EMERALD")) return 12000;
        if (n.equals("EMERALD_BLOCK")) return 108000;
        if (n.equals("GOLD_INGOT")) return 4500;
        if (n.equals("GOLD_BLOCK")) return 40500;
        if (n.equals("IRON_INGOT")) return 2500;
        if (n.equals("IRON_BLOCK")) return 22500;
        if (n.equals("LAPIS_LAZULI") || n.equals("REDSTONE") || n.equals("QUARTZ")) return 900;
        if (n.equals("COAL") || n.equals("COPPER_INGOT")) return 700;

        if (n.startsWith("IRON_")) return 9000;
        if (n.startsWith("GOLDEN_") || n.startsWith("CHAINMAIL_")) return 5500;
        if (n.startsWith("LEATHER_") || n.startsWith("STONE_") || n.startsWith("WOODEN_")) return 1800;
        if (n.equals("BOW") || n.equals("CROSSBOW") || n.equals("SHIELD")) return 10000;

        if (n.contains("PISTON") || n.equals("OBSERVER") || n.equals("HOPPER") || n.equals("DISPENSER") || n.equals("DROPPER")) return 4000;
        if (n.equals("TNT")) return 7500;
        if (n.equals("SLIME_BLOCK") || n.equals("HONEY_BLOCK")) return 9000;

        if (mat.isBlock()) return 450;
        return 800;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only players can use this command.");
            return true;
        }

        if (command.getName().equalsIgnoreCase("sell")) {
            openSellGui(player);
            return true;
        }

        var argList = Arrays.asList(args);

        if (argList.size() == 1 && argList.get(0).equalsIgnoreCase("reload")) {
            if (!player.hasPermission("dobishop.admin")) {
                player.sendMessage(ChatColor.RED + "You don't have permission!");
                return true;
            }
            setupFiles();
            player.sendMessage(ChatColor.GREEN + "Dobi Quick Buy reloaded!");
            return true;
        }

        if (argList.size() == 2 && argList.get(0).equalsIgnoreCase("setprice")) {
            if (!player.hasPermission("dobishop.admin")) {
                player.sendMessage(ChatColor.RED + "You don't have permission!");
                return true;
            }
            ItemStack hand = player.getInventory().getItemInMainHand();
            if (hand.getType() == Material.AIR) {
                player.sendMessage(ChatColor.RED + "Hold an item in your main hand first!");
                return true;
            }
            try {
                double newPrice = Double.parseDouble(argList.get(1));
                if (newPrice < 0) {
                    player.sendMessage(ChatColor.RED + "Price cannot be negative.");
                    return true;
                }
                pricesConfig.set("prices." + hand.getType().name(), newPrice);
                savePrices();
                setupFiles();
                player.sendMessage(ChatColor.GREEN + "Set price of " + hand.getType().name() + " to $" + moneyFormat.format(newPrice));
            } catch (NumberFormatException e) {
                player.sendMessage(ChatColor.RED + "Invalid number.");
            }
            return true;
        }

        ShopSession session = sessions.computeIfAbsent(player.getUniqueId(), k -> new ShopSession());
        session.chatMode = ChatMode.NONE;
        session.pendingEntry = null;
        openPersonalQuickBuy(player);
        return true;
    }

    public void openSellGui(Player player) {
        String title = ChatColor.translateAlternateColorCodes('&', "&a&lDOBI SELL &8» &fPut Items Here");
        Inventory inv = Bukkit.createInventory(null, 54, title);

        ItemStack filler = createGuiItem(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = 45; i < 54; i++) inv.setItem(i, filler);

        inv.setItem(49, createGuiItem(
                Material.LIME_STAINED_GLASS_PANE,
                "&a&lSELL ITEMS",
                "&7Click here or press &eESC &7to sell",
                "&7all items placed above!"
        ));

        player.openInventory(inv);
    }

    private void processSellInventory(Player player, Inventory inv) {
        double totalEarned = 0;
        int totalSoldItems = 0;
        List<ItemStack> unsellable = new ArrayList<>();

        for (int i = 0; i < 45; i++) {
            ItemStack item = inv.getItem(i);
            if (item == null || item.getType() == Material.AIR) continue;
            inv.setItem(i, null);

            double unitSellValue = calculateItemSellValue(item);
            if (unitSellValue > 0) {
                totalEarned += unitSellValue * item.getAmount();
                totalSoldItems += item.getAmount();
            } else {
                unsellable.add(item);
            }
        }

        for (ItemStack ret : unsellable) {
            var left = player.getInventory().addItem(ret);
            left.values().forEach(drop -> player.getWorld().dropItemNaturally(player.getLocation(), drop));
        }

        if (totalEarned > 0) {
            econ.depositPlayer(player, totalEarned);
            player.sendMessage(ChatColor.GOLD + "DOBI SELL » " + ChatColor.GREEN + "Sold "
                    + totalSoldItems + " items for $" + moneyFormat.format(totalEarned) + "!");
            player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.2f);
        } else if (!unsellable.isEmpty()) {
            player.sendMessage(ChatColor.RED + "Those items cannot be sold!");
            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
        }
    }

    private double calculateItemSellValue(ItemStack item) {
        Material mat = item.getType();
        if (mat == Material.ENCHANTED_BOOK && item.getItemMeta() instanceof EnchantmentStorageMeta meta) {
            double val = 0;
            for (var entry : meta.getStoredEnchants().entrySet()) {
                val += getEnchantPricePerLevel(entry.getKey()) * entry.getValue() * 0.5;
            }
            return val;
        }
        if (mat == Material.POTION || mat == Material.SPLASH_POTION || mat == Material.LINGERING_POTION) {
            return 8000;
        }
        Double buyPrice = itemPrices.get(mat);
        if (buyPrice == null || buyPrice <= 0) return 0;

        double base = buyPrice * 0.5;
        if (item.hasItemMeta() && item.getItemMeta().hasEnchants()) {
            base += calculateEnchantCost(item.getItemMeta().getEnchants()) * 0.5;
        }
        return base;
    }
      public void openPersonalQuickBuy(Player player) {
        ShopSession session = sessions.computeIfAbsent(player.getUniqueId(), k -> new ShopSession());
        session.targetSlot = -1;

        String title = ChatColor.translateAlternateColorCodes('&',
                session.deleteMode ? "&c&lDELETE MODE &8» &fMy Quick Buy" : "&6&lDOBI QUICK BUY &8» &fMy Page");
        Inventory inv = Bukkit.createInventory(null, 54, title);

        for (int slot = 0; slot < 45; slot++) {
            ShopEntry entry = getPlayerSlotEntry(player.getUniqueId(), slot);

            if (entry == null) {
                if (!session.deleteMode) {
                    inv.setItem(slot, createGuiItem(
                            Material.WHITE_STAINED_GLASS_PANE,
                            "&f+ Empty Quick Buy Slot",
                            "&7Click to pick an item for this slot"
                    ));
                }
                continue;
            }

            if (session.deleteMode) {
                inv.setItem(slot, createFromTemplate(
                        entry.template,
                        "&c&l[REMOVE] &f" + entry.displayName,
                        "&7Price: &a$" + moneyFormat.format(entry.price),
                        "",
                        "&c&lCLICK TO REMOVE FROM YOUR PAGE"
                ));
                continue;
            }

            if (!entry.stackable) {
                if (entry.enchantable) {
                    inv.setItem(slot, createFromTemplate(
                            entry.template,
                            "&f" + entry.displayName,
                            "&7Price (1x): &a$" + moneyFormat.format(entry.price),
                            "&8(Unstackable - Max 1x)",
                            "",
                            "&eLeft-Click &8» &7Buy 1x now",
                            "&bRight-Click &8» &7Enchant & Buy 1x"
                    ));
                } else {
                    inv.setItem(slot, createFromTemplate(
                            entry.template,
                            "&f" + entry.displayName,
                            "&7Price (1x): &a$" + moneyFormat.format(entry.price),
                            "&8(Unstackable - Max 1x)",
                            "",
                            "&eClick &8» &7Buy 1x now"
                    ));
                }
            } else {
                inv.setItem(slot, createFromTemplate(
                        entry.template,
                        "&f" + entry.displayName,
                        "&7Price per 1x: &a$" + moneyFormat.format(entry.price),
                        "&7Price per 64x: &a$" + moneyFormat.format(entry.price * 64),
                        "",
                        "&eClick &8» &7Enter amount in chat",
                        "&6Shift-Click &8» &7Instant buy 64x"
                ));
            }
        }

        ItemStack filler = createGuiItem(
                session.deleteMode ? Material.RED_STAINED_GLASS_PANE : Material.GRAY_STAINED_GLASS_PANE,
                " "
        );
        for (int i = 45; i < 54; i++) inv.setItem(i, filler);

        inv.setItem(46, createGuiItem(
                Material.EMERALD,
                "&a&lYour Balance",
                "&7Money: &a$" + moneyFormat.format(econ.getBalance(player))
        ));

        inv.setItem(49, createGuiItem(
                Material.OAK_SIGN,
                "&b&lSearch Item",
                "&7Click to search items, books or potions",
                "&7and add them to your Quick Buy."
        ));

        if (session.deleteMode) {
            inv.setItem(52, createGuiItem(
                    Material.TNT,
                    "&c&lDELETE MODE: ON",
                    "&7Click any item on your page",
                    "&7to remove it from your Quick Buy.",
                    "",
                    "&eClick here to turn OFF"
            ));
        } else {
            inv.setItem(52, createGuiItem(
                    Material.BARRIER,
                    "&c&lDelete Mode: OFF",
                    "&7Remove items from your personal",
                    "&7Quick Buy page.",
                    "",
                    "&eClick here to turn ON"
            ));
        }

        player.openInventory(inv);
    }

    private List<ShopEntry> getFilteredCatalog(String query) {
        String q = query.toLowerCase().trim();
        if (q.isEmpty()) return catalogEntries;
        List<ShopEntry> filtered = new ArrayList<>();
        for (ShopEntry entry : catalogEntries) {
            if (entry.displayName.toLowerCase().contains(q) || entry.id.toLowerCase().contains(q)) {
                filtered.add(entry);
            }
        }
        return filtered;
    }

    public void openCatalogPicker(Player player, int page) {
        ShopSession session = sessions.computeIfAbsent(player.getUniqueId(), k -> new ShopSession());
        List<ShopEntry> filtered = getFilteredCatalog(session.searchQuery);

        int itemsPerPage = 45;
        int maxPages = Math.max(1, (int) Math.ceil((double) filtered.size() / itemsPerPage));
        page = Math.max(0, Math.min(maxPages - 1, page));
        session.catalogPage = page;

        String title = ChatColor.translateAlternateColorCodes('&',
                "&6&lSELECT ITEM &8» &fPage " + (page + 1) + "/" + maxPages);
        Inventory inv = Bukkit.createInventory(null, 54, title);

        int start = page * itemsPerPage;
        int end = Math.min(start + itemsPerPage, filtered.size());

        for (int i = start; i < end; i++) {
            ShopEntry entry = filtered.get(i);
            inv.setItem(i - start, createFromTemplate(
                    entry.template,
                    "&f" + entry.displayName,
                    "&7Price (1x): &a$" + moneyFormat.format(entry.price),
                    "",
                    "&aClick to add to your Quick Buy"
            ));
        }

        ItemStack gray = createGuiItem(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = 45; i < 54; i++) inv.setItem(i, gray);

        if (page > 0) {
            inv.setItem(45, createGuiItem(Material.ARROW, "&e« Previous Page"));
        }

        inv.setItem(48, createGuiItem(Material.BARRIER, "&c« Back to My Page"));

        inv.setItem(50, createGuiItem(
                Material.OAK_SIGN,
                "&b&lSearch Item",
                session.searchQuery.isEmpty() ? "&7Current filter: &fNone" : "&7Current filter: &e" + session.searchQuery,
                "&aClick to type search word"
        ));

        if (!session.searchQuery.isEmpty()) {
            inv.setItem(51, createGuiItem(Material.PAPER, "&eClear Search Filter"));
        }

        if (page < maxPages - 1) {
            inv.setItem(53, createGuiItem(Material.ARROW, "&eNext Page »"));
        }

        player.openInventory(inv);
    }

    public void openEnchantMenu(Player player, ShopEntry entry, boolean reset) {
        ShopSession session = sessions.computeIfAbsent(player.getUniqueId(), k -> new ShopSession());
        if (reset) {
            session.pendingEntry = entry;
            session.selectedEnchants.clear();
        }

        Material mat = entry.template.getType();
        String title = ChatColor.translateAlternateColorCodes('&', "&6&lENCHANT &8» &f" + entry.displayName);
        Inventory inv = Bukkit.createInventory(null, 45, title);

        ItemStack gray = createGuiItem(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < 45; i++) inv.setItem(i, gray);

        double enchantCost = calculateEnchantCost(session.selectedEnchants);
        double totalPrice = entry.price + enchantCost;

        ItemStack preview = entry.template.clone();
        ItemMeta pMeta = preview.getItemMeta();
        for (var e : session.selectedEnchants.entrySet()) {
            pMeta.addEnchant(e.getKey(), e.getValue(), true);
        }
        pMeta.setLore(Arrays.asList(
                ChatColor.GRAY + "Amount: " + ChatColor.WHITE + "1x",
                ChatColor.GRAY + "Total Cost: " + ChatColor.GREEN + "$" + moneyFormat.format(totalPrice)
        ));
        preview.setItemMeta(pMeta);
        inv.setItem(13, preview);

        var enchants = getAvailableEnchants(mat);
        var enchSlots = Arrays.asList(19, 20, 21, 22, 23, 24, 25);
        int idx = 0;
        for (Enchantment ench : enchants) {
            if (idx >= enchSlots.size()) break;
            int currentLvl = session.selectedEnchants.getOrDefault(ench, 0);
            int maxLvl = ench.getMaxLevel();
            double costPerLvl = getEnchantPricePerLevel(ench);

            ItemStack book = createGuiItem(
                    currentLvl > 0 ? Material.ENCHANTED_BOOK : Material.BOOK,
                    (currentLvl > 0 ? "&b&l" : "&7") + formatEnchantName(ench) + " &8(" + currentLvl + "/" + maxLvl + ")",
                    "&7Cost per level: &a+$" + moneyFormat.format(costPerLvl),
                    "&eClick to cycle level"
            );
            inv.setItem(enchSlots.get(idx++), book);
        }

        inv.setItem(36, createGuiItem(Material.ARROW, "&c« Back to My Page"));
        inv.setItem(40, createGuiItem(
                Material.LIME_STAINED_GLASS_PANE,
                "&a&lBUY 1x FOR $" + moneyFormat.format(totalPrice),
                "&7Your Balance: &e$" + moneyFormat.format(econ.getBalance(player))
        ));

        player.openInventory(inv);
    }
       @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        String title = ChatColor.stripColor(event.getView().getTitle());
        if (title.equals("DOBI SELL » Put Items Here") && event.getPlayer() instanceof Player player) {
            processSellInventory(player, event.getInventory());
        }
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        String title = ChatColor.stripColor(event.getView().getTitle());
        if (!(event.getWhoClicked() instanceof Player player)) return;

        if (title.equals("DOBI SELL » Put Items Here")) {
            int rawSlot = event.getRawSlot();
            if (rawSlot >= 45 && rawSlot < 54) {
                event.setCancelled(true);
                if (rawSlot == 49) {
                    player.closeInventory();
                }
            }
            return;
        }

        if (!title.startsWith("DOBI QUICK BUY » ") && !title.startsWith("DELETE MODE » ")
                && !title.startsWith("SELECT ITEM » ") && !title.startsWith("ENCHANT » ")) {
            return;
        }

        event.setCancelled(true);
        ItemStack clicked = event.getCurrentItem();
        if (clicked == null || clicked.getType() == Material.AIR) return;

        ShopSession session = sessions.computeIfAbsent(player.getUniqueId(), k -> new ShopSession());
        int slot = event.getRawSlot();
        if (slot >= event.getView().getTopInventory().getSize()) return;

        if (title.startsWith("ENCHANT » ") && session.pendingEntry != null) {
            ShopEntry entry = session.pendingEntry;
            Material mat = entry.template.getType();
            if (slot == 36) {
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1f);
                openPersonalQuickBuy(player);
                return;
            }
            if (slot == 40) {
                purchaseEntry(player, entry, 1, session.selectedEnchants);
                openEnchantMenu(player, entry, false);
                return;
            }

            var enchants = getAvailableEnchants(mat);
            var enchSlots = Arrays.asList(19, 20, 21, 22, 23, 24, 25);
            for (int i = 0; i < enchSlots.size() && i < enchants.size(); i++) {
                if (slot == enchSlots.get(i)) {
                    Enchantment ench = enchants.get(i);
                    int cur = session.selectedEnchants.getOrDefault(ench, 0);
                    int next = (cur + 1 > ench.getMaxLevel()) ? 0 : cur + 1;
                    if (next == 0) session.selectedEnchants.remove(ench);
                    else session.selectedEnchants.put(ench, next);

                    player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.4f);
                    openEnchantMenu(player, entry, false);
                    return;
                }
            }
            return;
        }

        if (title.startsWith("SELECT ITEM » ")) {
            if (slot == 45 && clicked.getType() == Material.ARROW) {
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1f);
                openCatalogPicker(player, session.catalogPage - 1);
                return;
            }
            if (slot == 53 && clicked.getType() == Material.ARROW) {
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1f);
                openCatalogPicker(player, session.catalogPage + 1);
                return;
            }
            if (slot == 48) {
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1f);
                openPersonalQuickBuy(player);
                return;
            }
            if (slot == 50) {
                startSearchPrompt(player, session);
                return;
            }
            if (slot == 51 && clicked.getType() == Material.PAPER) {
                session.searchQuery = "";
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1f);
                openCatalogPicker(player, 0);
                return;
            }
            if (slot >= 0 && slot < 45) {
                List<ShopEntry> filtered = getFilteredCatalog(session.searchQuery);
                int index = (session.catalogPage * 45) + slot;
                if (index < 0 || index >= filtered.size()) return;

                ShopEntry chosen = filtered.get(index);
                int destSlot = (session.targetSlot >= 0 && session.targetSlot < 45)
                        ? session.targetSlot
                        : findFirstFreeSlot(player.getUniqueId());

                if (destSlot == -1) {
                    player.sendMessage(ChatColor.RED + "Your Quick Buy page is full! Use Delete Mode to remove an item first.");
                    player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
                    openPersonalQuickBuy(player);
                    return;
                }

                setPlayerSlotEntry(player.getUniqueId(), destSlot, chosen.id);
                player.sendMessage(ChatColor.GOLD + "DOBI QUICK BUY » " + ChatColor.GREEN + "Added " + chosen.displayName + " to your Quick Buy!");
                player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.3f);
                openPersonalQuickBuy(player);
            }
            return;
        }

        if (slot == 49) {
            session.targetSlot = findFirstFreeSlot(player.getUniqueId());
            startSearchPrompt(player, session);
            return;
        }
        if (slot == 52) {
            session.deleteMode = !session.deleteMode;
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, session.deleteMode ? 0.7f : 1.3f);
            openPersonalQuickBuy(player);
            return;
        }

        if (slot >= 0 && slot < 45) {
            ShopEntry existing = getPlayerSlotEntry(player.getUniqueId(), slot);

            if (existing == null) {
                if (!session.deleteMode) {
                    session.targetSlot = slot;
                    session.searchQuery = "";
                    player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1f);
                    openCatalogPicker(player, 0);
                }
                return;
            }

            if (session.deleteMode) {
                setPlayerSlotEntry(player.getUniqueId(), slot, null);
                player.sendMessage(ChatColor.RED + "Removed " + existing.displayName + " from your Quick Buy page!");
                player.playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, 1f, 1f);
                openPersonalQuickBuy(player);
                return;
            }

            if (!existing.stackable) {
                if (event.getClick() == ClickType.RIGHT && existing.enchantable) {
                    player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1f);
                    openEnchantMenu(player, existing, true);
                } else {
                    purchaseEntry(player, existing, 1, Collections.emptyMap());
                }
                return;
            }

            if (event.isShiftClick()) {
                purchaseEntry(player, existing, 64, Collections.emptyMap());
            } else {
                session.chatMode = ChatMode.BUY_AMOUNT;
                session.pendingEntry = existing;
                player.closeInventory();
                player.sendMessage("");
                player.sendMessage(ChatColor.GOLD + "DOBI QUICK BUY » " + ChatColor.WHITE + "Selected: " + ChatColor.AQUA + existing.displayName
                        + ChatColor.GRAY + " ($" + moneyFormat.format(existing.price) + " each)");
                player.sendMessage(ChatColor.YELLOW + "Type the amount you want to buy in chat (1 - 2304), or type 'cancel':");
                player.sendMessage("");
                player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.2f);
            }
        }
    }

    private void startSearchPrompt(Player player, ShopSession session) {
        session.chatMode = ChatMode.SEARCH_QUERY;
        player.closeInventory();
        player.sendMessage("");
        player.sendMessage(ChatColor.GOLD + "DOBI QUICK BUY » " + ChatColor.AQUA + "Type item, book or potion name to search (or 'cancel'):");
        player.sendMessage("");
        player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1.2f);
    }

    @EventHandler
    public void onPlayerChat(AsyncPlayerChatEvent event) {
        Player player = event.getPlayer();
        ShopSession session = sessions.get(player.getUniqueId());
        if (session == null || session.chatMode == ChatMode.NONE) return;

        event.setCancelled(true);
        ChatMode mode = session.chatMode;
        session.chatMode = ChatMode.NONE;
        String msg = event.getMessage().trim();

        if (mode == ChatMode.SEARCH_QUERY) {
            if (msg.equalsIgnoreCase("cancel") || msg.equalsIgnoreCase("exit")) {
                player.sendMessage(ChatColor.RED + "Search cancelled.");
                Bukkit.getScheduler().runTask(this, () -> openPersonalQuickBuy(player));
                return;
            }
            session.searchQuery = msg;
            Bukkit.getScheduler().runTask(this, () -> openCatalogPicker(player, 0));
            return;
        }

        if (mode == ChatMode.BUY_AMOUNT && session.pendingEntry != null) {
            ShopEntry entry = session.pendingEntry;
            session.pendingEntry = null;

            if (msg.equalsIgnoreCase("cancel") || msg.equalsIgnoreCase("exit")) {
                player.sendMessage(ChatColor.RED + "Purchase cancelled.");
                Bukkit.getScheduler().runTask(this, () -> openPersonalQuickBuy(player));
                return;
            }

            int amount;
            try {
                amount = Integer.parseInt(msg);
                } catch (NumberFormatException e) {
player.sendMessage(ChatColor.RED + "Invalid number! Purchase cancelled.");
return;
}
if (amount < 1 || amount > 2304) {
player.sendMessage(ChatColor.RED + "Amount must be between 1 and 2304!");
return;
}
int finalAmount = amount;
Bukkit.getScheduler().runTask(this, () -> {
purchaseEntry(player, entry, finalAmount, Collections.emptyMap());
openPersonalQuickBuy(player);
});
}
}
private void purchaseEntry(Player player, ShopEntry entry, int amount, Map<Enchantment, Integer> enchants) {
if (!entry.stackable && amount > 1) {
amount = 1;
}
double enchantCost = calculateEnchantCost(enchants);
double totalCost = (entry.price + enchantCost) * amount;
if (!econ.has(player, totalCost)) {
player.sendMessage(ChatColor.RED + "You don't have enough money! Need $" + moneyFormat.format(totalCost));
player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
return;
}
econ.withdrawPlayer(player, totalCost);
int remaining = amount;
int maxStack = entry.template.getMaxStackSize();
while (remaining > 0) {
int give = Math.min(remaining, maxStack);
ItemStack stack = entry.template.clone();
stack.setAmount(give);
if (!enchants.isEmpty()) {
ItemMeta meta = stack.getItemMeta();
for (var e : enchants.entrySet()) {
meta.addEnchant(e.getKey(), e.getValue(), true);
}
stack.setItemMeta(meta);
}
var overflow = player.getInventory().addItem(stack);
overflow.values().forEach(drop -> player.getWorld().dropItemNaturally(player.getLocation(), drop));
remaining -= give;
}
player.sendMessage(ChatColor.GOLD + "DOBI QUICK BUY » " + ChatColor.GREEN + "Bought "
+ amount + "x " + entry.displayName + " for $" + moneyFormat.format(totalCost) + "!");
player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.2f);
}
private List<Enchantment> getAvailableEnchants(Material mat) {
String n = mat.name();
if (n.endsWith("_HELMET")) {
return Arrays.asList(Enchantment.PROTECTION_ENVIRONMENTAL, Enchantment.DURABILITY, Enchantment.OXYGEN, Enchantment.WATER_WORKER, Enchantment.MENDING);
}
if (n.endsWith("_CHESTPLATE") || n.endsWith("_LEGGINGS")) {
return Arrays.asList(Enchantment.PROTECTION_ENVIRONMENTAL, Enchantment.DURABILITY, Enchantment.THORNS, Enchantment.MENDING);
}
if (n.endsWith("_BOOTS")) {
return Arrays.asList(Enchantment.PROTECTION_ENVIRONMENTAL, Enchantment.PROTECTION_FALL, Enchantment.DEPTH_STRIDER, Enchantment.DURABILITY, Enchantment.MENDING);
}
if (n.endsWith("_SWORD")) {
return Arrays.asList(Enchantment.DAMAGE_ALL, Enchantment.DURABILITY, Enchantment.FIRE_ASPECT, Enchantment.LOOT_BONUS_MOBS, Enchantment.SWEEPING_EDGE, Enchantment.MENDING);
}
if (n.endsWith("_AXE")) {
return Arrays.asList(Enchantment.DAMAGE_ALL, Enchantment.DIG_SPEED, Enchantment.DURABILITY, Enchantment.SILK_TOUCH, Enchantment.MENDING);
}
if (n.endsWith("_PICKAXE") || n.endsWith("_SHOVEL")) {
return Arrays.asList(Enchantment.DIG_SPEED, Enchantment.DURABILITY, Enchantment.LOOT_BONUS_BLOCKS, Enchantment.SILK_TOUCH, Enchantment.MENDING);
}
if (n.equals("BOW")) {
return Arrays.asList(Enchantment.ARROW_DAMAGE, Enchantment.ARROW_KNOCKBACK, Enchantment.ARROW_FIRE, Enchantment.ARROW_INFINITE, Enchantment.DURABILITY);
}
if (n.equals("ELYTRA")) {
return Arrays.asList(Enchantment.DURABILITY, Enchantment.MENDING);
}
return Collections.emptyList();
}
private double getEnchantPricePerLevel(Enchantment ench) {
if (ench.equals(Enchantment.MENDING)) return 300000;
if (ench.equals(Enchantment.PROTECTION_ENVIRONMENTAL)) return 65000;
if (ench.equals(Enchantment.DAMAGE_ALL)) return 75000;
if (ench.equals(Enchantment.DIG_SPEED)) return 50000;
if (ench.equals(Enchantment.LOOT_BONUS_BLOCKS) || ench.equals(Enchantment.LOOT_BONUS_MOBS)) return 85000;
if (ench.equals(Enchantment.SILK_TOUCH)) return 110000;
if (ench.equals(Enchantment.DURABILITY)) return 45000;
return 35000;
}
private double calculateEnchantCost(Map<Enchantment, Integer> enchants) {
double sum = 0;
for (var entry : enchants.entrySet()) {
sum += getEnchantPricePerLevel(entry.getKey()) * entry.getValue();
}
return sum;
}
private String toRoman(int num) {
if (num == 1) return "I";
if (num == 2) return "II";
if (num == 3) return "III";
if (num == 4) return "IV";
if (num == 5) return "V";
return String.valueOf(num);
}
private String formatMaterialName(Material mat) {
var parts = mat.name().toLowerCase().split("_");
StringBuilder sb = new StringBuilder();
for (String p : parts) {
if (!p.isEmpty()) {
sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1)).append(" ");
}
}
return sb.toString().trim();
}
private String formatEnchantName(Enchantment ench) {
String key = ench.getKey().getKey();
var parts = key.split("_");
StringBuilder sb = new StringBuilder();
for (String p : parts) {
if (!p.isEmpty()) {
sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1)).append(" ");
}
}
return sb.toString().trim();
}
private ItemStack createGuiItem(Material mat, String name, String... loreLines) {
return createFromTemplate(new ItemStack(mat, 1), name, loreLines);
}
private ItemStack createFromTemplate(ItemStack base, String name, String... loreLines) {
ItemStack item = base.clone();
ItemMeta meta = item.getItemMeta();
meta.setDisplayName(ChatColor.translateAlternateColorCodes('&', name));
if (loreLines != null && loreLines.length > 0) {
var lore = new ArrayList();
for (String line : loreLines) {
lore.add(ChatColor.translateAlternateColorCodes('&', line));
}
meta.setLore(lore);
}
meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
item.setItemMeta(meta);
return item;
}
}

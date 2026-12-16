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
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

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
    private final List<Material> catalogItems = new ArrayList<>();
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

    private enum ChatMode {
        NONE, BUY_AMOUNT, SEARCH_QUERY
    }

    private static class ShopSession {
        int catalogPage = 0;
        int targetSlot = -1;
        String searchQuery = "";
        boolean deleteMode = false;
        ChatMode chatMode = ChatMode.NONE;
        Material pendingMaterial = null;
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
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("DobiQuickBuy enabled with " + catalogItems.size() + " items!");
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
        catalogItems.clear();

        pricesFile = new File(getDataFolder(), "prices.yml");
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
                catalogItems.add(mat);
            }
        }

        if (modified) {
            savePrices();
        }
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

    private Material getPlayerSlotItem(UUID uuid, int slot) {
        String matName = playersConfig.getString(uuid + ".slots." + slot);
        if (matName == null || matName.isEmpty()) return null;
        Material mat = Material.matchMaterial(matName);
        if (mat == null || !itemPrices.containsKey(mat)) return null;
        return mat;
    }

    private void setPlayerSlotItem(UUID uuid, int slot, Material mat) {
        if (mat == null) {
            playersConfig.set(uuid + ".slots." + slot, null);
        } else {
            playersConfig.set(uuid + ".slots." + slot, mat.name());
        }
        savePlayers();
    }

    private int findFirstFreeSlot(UUID uuid) {
        for (int i = 0; i < 45; i++) {
            if (getPlayerSlotItem(uuid, i) == null) return i;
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
if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
if (!sender.hasPermission("dobishop.admin")) {
sender.sendMessage(ChatColor.RED + "You don't have permission!");
return true;
}
setupFiles();
sender.sendMessage(ChatColor.GREEN + "Dobi Quick Buy reloaded!");
return true;
}
if (!(sender instanceof Player player)) {
sender.sendMessage("Only players can use this command.");
return true;
}
if (args.length == 2 && args[0].equalsIgnoreCase("setprice")) {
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
double newPrice = Double.parseDouble(args[1]);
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
session.pendingMaterial = null;
openPersonalQuickBuy(player);
return true;
}

#### Část 2 (vlož hned na konec Části 1):
```java
    public void openPersonalQuickBuy(Player player) {
        ShopSession session = sessions.computeIfAbsent(player.getUniqueId(), k -> new ShopSession());
        session.targetSlot = -1;

        String title = ChatColor.translateAlternateColorCodes('&',
                session.deleteMode ? "&c&lDELETE MODE &8» &fMy Quick Buy" : "&6&lDOBI QUICK BUY &8» &fMy Page");
        Inventory inv = Bukkit.createInventory(null, 54, title);

        for (int slot = 0; slot < 45; slot++) {
            Material mat = getPlayerSlotItem(player.getUniqueId(), slot);

            if (mat == null) {
                if (!session.deleteMode) {
                    inv.setItem(slot, createGuiItem(
                            Material.LIGHT_GRAY_STAINED_GLASS_PANE,
                            "&7+ Empty Quick Buy Slot",
                            "&8Click to pick an item for this slot"
                    ));
                }
                continue;
            }

            double price = itemPrices.getOrDefault(mat, 1000.0);

            if (session.deleteMode) {
                inv.setItem(slot, createGuiItem(
                        mat,
                        "&c&l[REMOVE] &f" + formatMaterialName(mat),
                        "&7Price: &a$" + moneyFormat.format(price),
                        "",
                        "&c&lCLICK TO REMOVE FROM YOUR PAGE"
                ));
                continue;
            }

            boolean stackable = mat.getMaxStackSize() > 1;
            boolean enchantable = !getAvailableEnchants(mat).isEmpty();

            if (!stackable) {
                if (enchantable) {
                    inv.setItem(slot, createGuiItem(
                            mat,
                            "&f" + formatMaterialName(mat),
                            "&7Price (1x): &a$" + moneyFormat.format(price),
                            "&8(Unstackable - Max 1x)",
                            "",
                            "&eLeft-Click &8» &7Buy 1x now",
                            "&bRight-Click &8» &7Enchant & Buy 1x"
                    ));
                } else {
                    inv.setItem(slot, createGuiItem(
                            mat,
                            "&f" + formatMaterialName(mat),
                            "&7Price (1x): &a$" + moneyFormat.format(price),
                            "&8(Unstackable - Max 1x)",
                            "",
                            "&eClick &8» &7Buy 1x now"
                    ));
                }
            } else {
                inv.setItem(slot, createGuiItem(
                        mat,
                        "&f" + formatMaterialName(mat),
                        "&7Price per 1x: &a$" + moneyFormat.format(price),
                        "&7Price per 64x: &a$" + moneyFormat.format(price * 64),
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

        // Slot 46: Balance
        inv.setItem(46, createGuiItem(
                Material.EMERALD,
                "&a&lYour Balance",
                "&7Money: &a$" + moneyFormat.format(econ.getBalance(player))
        ));

        // Slot 49: Search Sign
        inv.setItem(49, createGuiItem(
                Material.OAK_SIGN,
                "&b&lSearch Item",
                "&7Click to search any item by name",
                "&7and add it to your Quick Buy."
        ));

        // Slot 52: Delete Mode Toggle (only affects player's own page)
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

    public void openCatalogPicker(Player player, int page) {
        ShopSession session = sessions.computeIfAbsent(player.getUniqueId(), k -> new ShopSession());

        List<Material> filtered = new ArrayList<>();
        String q = session.searchQuery.toLowerCase().trim();
        for (Material mat : catalogItems) {
            if (q.isEmpty() || mat.name().toLowerCase().contains(q) || formatMaterialName(mat).toLowerCase().contains(q)) {
                filtered.add(mat);
            }
        }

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
            Material mat = filtered.get(i);
            double price = itemPrices.getOrDefault(mat, 1000.0);
            inv.setItem(i - start, createGuiItem(
                    mat,
                    "&f" + formatMaterialName(mat),
                    "&7Price (1x): &a$" + moneyFormat.format(price),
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

    public void openEnchantMenu(Player player, Material mat, boolean reset) {
        ShopSession session = sessions.computeIfAbsent(player.getUniqueId(), k -> new ShopSession());
        if (reset) {
            session.pendingMaterial = mat;
            session.selectedEnchants.clear();
        }

        String title = ChatColor.translateAlternateColorCodes('&', "&6&lENCHANT &8» &f" + formatMaterialName(mat));
        Inventory inv = Bukkit.createInventory(null, 45, title);

        ItemStack gray = createGuiItem(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < 45; i++) inv.setItem(i, gray);

        double basePrice = itemPrices.getOrDefault(mat, 1000.0);
        double enchantCost = calculateEnchantCost(session.selectedEnchants);
        double totalPrice = basePrice + enchantCost;

        ItemStack preview = new ItemStack(mat, 1);
        ItemMeta pMeta = preview.getItemMeta();
        for (var entry : session.selectedEnchants.entrySet()) {
            pMeta.addEnchant(entry.getKey(), entry.getValue(), true);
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
    public void onInventoryClick(InventoryClickEvent event) {
        String title = ChatColor.stripColor(event.getView().getTitle());
        if (!title.startsWith("DOBI QUICK BUY » ") && !title.startsWith("DELETE MODE » ")
                && !title.startsWith("SELECT ITEM » ") && !title.startsWith("ENCHANT » ")) {
            return;
        }

        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) return;
        ItemStack clicked = event.getCurrentItem();
        if (clicked == null || clicked.getType() == Material.AIR) return;

        ShopSession session = sessions.computeIfAbsent(player.getUniqueId(), k -> new ShopSession());
        int slot = event.getRawSlot();
        if (slot >= event.getView().getTopInventory().getSize()) return;

        // 1. Enchant Menu
        if (title.startsWith("ENCHANT » ") && session.pendingMaterial != null) {
            Material mat = session.pendingMaterial;
            if (slot == 36) {
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1f);
                openPersonalQuickBuy(player);
                return;
            }
            if (slot == 40) {
                purchaseItem(player, mat, 1, session.selectedEnchants);
                openEnchantMenu(player, mat, false);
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
                    openEnchantMenu(player, mat, false);
                    return;
                }
            }
            return;
        }

        // 2. Catalog Picker Menu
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
                Material mat = clicked.getType();
                if (!itemPrices.containsKey(mat)) return;

                int destSlot = (session.targetSlot >= 0 && session.targetSlot < 45)
                        ? session.targetSlot
                        : findFirstFreeSlot(player.getUniqueId());

                if (destSlot == -1) {
                    player.sendMessage(ChatColor.RED + "Your Quick Buy page is full! Use Delete Mode to remove an item first.");
                    player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
                    openPersonalQuickBuy(player);
                    return;
                }

                setPlayerSlotItem(player.getUniqueId(), destSlot, mat);
                player.sendMessage(ChatColor.GOLD + "DOBI QUICK BUY » " + ChatColor.GREEN + "Added " + formatMaterialName(mat) + " to your Quick Buy!");
                player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.3f);
                openPersonalQuickBuy(player);
            }
            return;
        }

        // 3. Personal Quick Buy Page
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
            Material existing = getPlayerSlotItem(player.getUniqueId(), slot);

            // Empty slot clicked -> Open catalog to pick item for this slot
            if (existing == null) {
                if (!session.deleteMode) {
                    session.targetSlot = slot;
                    session.searchQuery = "";
                    player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1f);
                    openCatalogPicker(player, 0);
                }
                return;
            }

            // Delete mode active -> Remove ONLY from this player's personal page
            if (session.deleteMode) {
                setPlayerSlotItem(player.getUniqueId(), slot, null);
                player.sendMessage(ChatColor.RED + "Removed " + formatMaterialName(existing) + " from your Quick Buy page!");
                player.playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, 1f, 1f);
                openPersonalQuickBuy(player);
                return;
            }

            // Unstackable item -> Max 1x (or Right-Click to Enchant)
            if (existing.getMaxStackSize() == 1) {
                if (event.getClick() == ClickType.RIGHT && !getAvailableEnchants(existing).isEmpty()) {
                    player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1f);
                    openEnchantMenu(player, existing, true);
                } else {
                    purchaseItem(player, existing, 1, Collections.emptyMap());
                }
                return;
            }

            // Stackable item -> Shift-Click for 64x, normal Click asks amount in chat
            if (event.isShiftClick()) {
                purchaseItem(player, existing, 64, Collections.emptyMap());
            } else {
                session.chatMode = ChatMode.BUY_AMOUNT;
                session.pendingMaterial = existing;
                player.closeInventory();
                double unitPrice = itemPrices.getOrDefault(existing, 1000.0);
                player.sendMessage("");
                player.sendMessage(ChatColor.GOLD + "DOBI QUICK BUY » " + ChatColor.WHITE + "Selected: " + ChatColor.AQUA + formatMaterialName(existing)
                        + ChatColor.GRAY + " ($" + moneyFormat.format(unitPrice) + " each)");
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
        player.sendMessage(ChatColor.GOLD + "DOBI QUICK BUY » " + ChatColor.AQUA + "Type the item name to search in chat (e.g., 'diamond', 'wood', 'crystal'), or 'cancel':");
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

        if (mode == ChatMode.BUY_AMOUNT && session.pendingMaterial != null) {
            Material mat = session.pendingMaterial;
            session.pendingMaterial = null;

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
purchaseItem(player, mat, finalAmount, Collections.emptyMap());
openPersonalQuickBuy(player);
});
}
}
private void purchaseItem(Player player, Material mat, int amount, Map<Enchantment, Integer> enchants) {
if (mat.getMaxStackSize() == 1 && amount > 1) {
amount = 1;
}
double basePrice = itemPrices.getOrDefault(mat, 1000.0);
double enchantCost = calculateEnchantCost(enchants);
double totalCost = (basePrice + enchantCost) * amount;
if (!econ.has(player, totalCost)) {
player.sendMessage(ChatColor.RED + "You don't have enough money! Need $" + moneyFormat.format(totalCost));
player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
return;
}
econ.withdrawPlayer(player, totalCost);
int remaining = amount;
int maxStack = mat.getMaxStackSize();
while (remaining > 0) {
int give = Math.min(remaining, maxStack);
ItemStack stack = new ItemStack(mat, give);
if (!enchants.isEmpty()) {
ItemMeta meta = stack.getItemMeta();
for (var entry : enchants.entrySet()) {
meta.addEnchant(entry.getKey(), entry.getValue(), true);
}
stack.setItemMeta(meta);
}
var overflow = player.getInventory().addItem(stack);
overflow.values().forEach(drop -> player.getWorld().dropItemNaturally(player.getLocation(), drop));
remaining -= give;
}
player.sendMessage(ChatColor.GOLD + "DOBI QUICK BUY » " + ChatColor.GREEN + "Bought "
+ amount + "x " + formatMaterialName(mat) + " for $" + moneyFormat.format(totalCost) + "!");
player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.2f);
}
private List getAvailableEnchants(Material mat) {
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
ItemStack item = new ItemStack(mat);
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

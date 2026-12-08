package net.mca.server.world.data;

import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.inventory.CraftingInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.recipe.CraftingRecipe;
import net.minecraft.recipe.Ingredient;
import net.minecraft.recipe.RecipeManager;
import net.minecraft.recipe.RecipeType;
import net.minecraft.recipe.ShapedRecipe;
import net.minecraft.recipe.ShapelessRecipe;
import net.minecraft.registry.Registries;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.server.world.ServerWorld;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** Plans from the server's actual 3x3 recipe list. It never mutates a real inventory. */
final class VillageRecipes {
    interface Action {}
    record Gather(Item item) implements Action {}
    record Craft(Item item, CraftingRecipe recipe, Item[] grid) implements Action {}
    record Plan(Action first, Map<Item, Integer> rawMissing, boolean reachable, boolean limitReached) {}

    private final ServerWorld world;
    final RecipeManager manager;
    private final Map<Item, List<CraftingRecipe>> recipes = new HashMap<>();

    VillageRecipes(ServerWorld world) {
        this.world = world;
        this.manager = world.getRecipeManager();
        for (CraftingRecipe recipe : manager.listAllOfType(RecipeType.CRAFTING)) {
            // Special/dynamic recipes have no static output or describable 3x3 input.
            if (!(recipe instanceof ShapedRecipe || recipe instanceof ShapelessRecipe)
                    || !recipe.fits(3, 3) || recipe.isEmpty()) continue;
            ItemStack result = recipe.getOutput(world.getRegistryManager());
            if (!result.isEmpty() && !result.hasNbt()) {
                recipes.computeIfAbsent(result.getItem(), key -> new ArrayList<>()).add(recipe);
            }
        }
        recipes.values().forEach(list -> list.sort(Comparator.comparing(recipe -> recipe.getId().toString())));
    }

    boolean hasRecipe(Item item) { return recipes.containsKey(item); }

    Plan plan(Item item, int count, Map<Item, Integer> inventory, Predicate<Item> mayGather) {
        int[] budget = {4096};
        Draft draft = new Draft(inventory);
        Draft solved = reserve(item, count, draft, mayGather, new HashSet<>(), budget);
        return solved == null ? new Plan(null, Map.of(), false, budget[0] <= 0)
                : new Plan(solved.first, Map.copyOf(solved.missing), true, false);
    }

    private Draft reserve(Item item, int count, Draft draft, Predicate<Item> mayGather, Set<Item> active, int[] budget) {
        if (budget[0]-- <= 0) return null;
        int owned = Math.min(draft.stock.getOrDefault(item, 0), count);
        if (owned == count) {
            if (owned != 0) draft.stock.merge(item, -owned, Integer::sum);
            return draft;
        }
        int shortfall = count - owned;
        if (mayGather.test(item)) {
            if (owned != 0) draft.stock.merge(item, -owned, Integer::sum);
            draft.missing.merge(item, shortfall, Integer::sum);
            if (draft.first == null) draft.first = new Gather(item);
            return draft;
        }
        // Recipes may contain reverse conversions (e.g. one iron block <-> nine ingots).
        if (active.size() >= 12 || !active.add(item)) return null;
        try {
            for (CraftingRecipe recipe : recipes.getOrDefault(item, List.of())) {
                if (budget[0] <= 0) return null;
                Draft branch = new Draft(draft);
                if (owned != 0) branch.stock.merge(item, -owned, Integer::sum);
                int made = 0;
                while (made < shortfall) {
                    Item[] grid = new Item[9];
                    branch = inputs(recipe, 0, grid, branch, mayGather, active, budget);
                    if (branch == null) break;
                    Craft step = new Craft(item, recipe, grid);
                    CraftingInventory input = grid(step);
                    if (!recipe.matches(input, world)) { branch = null; break; }
                    ItemStack out = recipe.craft(input, world.getRegistryManager());
                    if (!out.isOf(item) || out.hasNbt()) { branch = null; break; }
                    if (branch.first == null) branch.first = step;
                    made += out.getCount();
                    for (ItemStack remainder : recipe.getRemainder(input)) {
                        if (!remainder.isEmpty() && !remainder.hasNbt()) {
                            branch.stock.merge(remainder.getItem(), remainder.getCount(), Integer::sum);
                        }
                    }
                }
                if (branch != null) {
                    branch.stock.merge(item, made - shortfall, Integer::sum);
                    return branch;
                }
            }
            return null;
        } finally {
            active.remove(item);
        }
    }

    private Draft inputs(CraftingRecipe recipe, int index, Item[] grid, Draft draft,
                         Predicate<Item> mayGather, Set<Item> active, int[] budget) {
        if (budget[0]-- <= 0) return null;
        var ingredients = recipe.getIngredients();
        if (index == ingredients.size()) return draft;
        Ingredient ingredient = ingredients.get(index);
        int slot = recipe instanceof ShapedRecipe shaped
                ? index / shaped.getWidth() * 3 + index % shaped.getWidth() : index;
        if (ingredient == Ingredient.EMPTY) return inputs(recipe, index + 1, grid, draft, mayGather, active, budget);
        List<Item> choices = new ArrayList<>();
        for (ItemStack stack : ingredient.getMatchingStacks()) {
            if (!stack.isEmpty() && !stack.hasNbt() && !choices.contains(stack.getItem())) choices.add(stack.getItem());
        }
        choices.sort(Comparator.<Item>comparingInt(it -> -draft.stock.getOrDefault(it, 0))
                .thenComparing(it -> !mayGather.test(it)).thenComparing(it -> Registries.ITEM.getId(it).toString()));
        for (Item ingredientItem : choices) {
            if (budget[0] <= 0) break;
            Draft branch = reserve(ingredientItem, 1, new Draft(draft), mayGather, active, budget);
            if (branch == null) continue;
            grid[slot] = ingredientItem;
            Draft result = inputs(recipe, index + 1, grid, branch, mayGather, active, budget);
            if (result != null) return result;
            grid[slot] = null;
        }
        return null;
    }

    static CraftingInventory grid(Craft action) {
        var screen = new ScreenHandler(null, 0) {
            @Override public boolean canUse(PlayerEntity player) { return false; }
            @Override public ItemStack quickMove(PlayerEntity player, int slot) { return ItemStack.EMPTY; }
        };
        var input = new CraftingInventory(screen, 3, 3);
        for (int i = 0; i < 9; i++) {
            Item item = action.grid()[i];
            if (item != null && item != Items.AIR) input.setStack(i, new ItemStack(item));
        }
        return input;
    }

    static Map<Item, Integer> counts(Item[] grid) {
        Map<Item, Integer> counts = new HashMap<>();
        for (Item item : grid) if (item != null) counts.merge(item, 1, Integer::sum);
        return counts;
    }

    private static final class Draft {
        final Map<Item, Integer> stock;
        final Map<Item, Integer> missing;
        Action first;

        Draft(Map<Item, Integer> stock) {
            this.stock = new HashMap<>(stock);
            this.missing = new HashMap<>();
        }

        Draft(Draft other) {
            stock = new HashMap<>(other.stock);
            missing = new HashMap<>(other.missing);
            first = other.first;
        }
    }
}

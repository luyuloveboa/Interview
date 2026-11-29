package recipemanager.fu2;

import java.util.*;

public class RecipeManager {
    static class Recipe {
        String name;
        List<String> ingredients, steps;
    }

    private final Map<String, Recipe> recipes = new HashMap<>();     // recipeId -> recipe
    private final Map<String, String> idByName = new HashMap<>();    // lower-case name -> recipeId
    private int created = 0;                                         // ids are never reused
    private final Set<String> users = new HashSet<>();               // [FU2 NEW] case-sensitive ids

    public RecipeManager() {}

    public String addRecipe(String name, List<String> ingredients, List<String> steps) {
        if (idByName.containsKey(lower(name))) return "";
        String id = "recipe" + (++created);
        Recipe r = new Recipe();
        recipes.put(id, r);
        set(id, r, name, ingredients, steps);
        return id;
    }

    public List<String> getRecipe(String recipeId) {
        Recipe r = recipes.get(recipeId);
        if (r == null) return List.of();
        return List.of(r.name, String.join(",", r.ingredients), String.join(",", r.steps));
    }

    public boolean updateRecipe(String recipeId, String name, List<String> ingredients, List<String> steps) {
        return apply(recipeId, name, ingredients, steps);
    }

    /** [FU2 NEW] false if the user already exists. */
    public boolean addUser(String userId) {
        return users.add(userId);
    }

    /** [FU2 NEW] Same as updateRecipe, but only for registered users (any user may edit any recipe). */
    public boolean editRecipe(String userId, String recipeId, String newName, List<String> newIngredients, List<String> newSteps) {
        return users.contains(userId) && apply(recipeId, newName, newIngredients, newSteps);
    }

    public boolean deleteRecipe(String recipeId) {
        Recipe r = recipes.remove(recipeId);
        if (r == null) return false;
        idByName.remove(lower(r.name));                              // the name is free again
        return true;
    }

    /** Whole-string, case-insensitive match; sorted by ingredient count, then id. */
    public List<String> searchRecipesByIngredient(String ingredient) {
        List<String> ids = new ArrayList<>();
        for (Map.Entry<String, Recipe> e : recipes.entrySet())
            for (String ing : e.getValue().ingredients)
                if (ing.equalsIgnoreCase(ingredient)) { ids.add(e.getKey()); break; }
        ids.sort(BY_COUNT);
        return ids;
    }

    /** "ingredient_count" or (anything else) "name"; ties by id. */
    public List<String> listRecipes(String sortBy) {
        List<String> ids = new ArrayList<>(recipes.keySet());
        ids.sort("ingredient_count".equals(sortBy) ? BY_COUNT : BY_NAME);
        return ids;
    }

    // ids compare by their number, so "recipe2" < "recipe10"
    private final Comparator<String> BY_ID = Comparator.comparingInt(id -> Integer.parseInt(id.substring("recipe".length())));
    private final Comparator<String> BY_COUNT = Comparator.<String>comparingInt(id -> recipes.get(id).ingredients.size()).thenComparing(BY_ID);
    private final Comparator<String> BY_NAME = Comparator.<String, String>comparing(id -> recipes.get(id).name).thenComparing(BY_ID);

    /** Replace a recipe's contents; the new name may only clash with the recipe itself. */
    private boolean apply(String recipeId, String name, List<String> ingredients, List<String> steps) {
        Recipe r = recipes.get(recipeId);
        String owner = idByName.get(lower(name));
        if (r == null || (owner != null && !owner.equals(recipeId))) return false;
        idByName.remove(lower(r.name));
        set(recipeId, r, name, ingredients, steps);
        return true;
    }

    private void set(String id, Recipe r, String name, List<String> ingredients, List<String> steps) {
        r.name = name;
        r.ingredients = new ArrayList<>(ingredients);                // copy: callers may change their lists
        r.steps = new ArrayList<>(steps);
        idByName.put(lower(name), id);
    }

    private static String lower(String s) { return s.toLowerCase(Locale.ROOT); }
}

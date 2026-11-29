package recipemanager.fu3;

import java.util.*;

public class RecipeManager {
    static class Recipe {
        String name;
        List<String> ingredients, steps;
        List<Version> history = new ArrayList<>();                   // [FU3 NEW] deleted together with the recipe
    }

    /** [FU3 NEW] The state after one updateRecipe / editRecipe / rollbackRecipe. */
    static class Version {
        final String name, editor;
        final List<String> ingredients, steps;

        Version(Recipe r, String editor) {
            name = r.name;
            ingredients = r.ingredients;                             // safe to share: set() always stores fresh copies
            steps = r.steps;
            this.editor = editor;
        }
    }

    private final Map<String, Recipe> recipes = new HashMap<>();     // recipeId -> recipe
    private final Map<String, String> idByName = new HashMap<>();    // lower-case name -> recipeId
    private int created = 0;                                         // ids are never reused
    private final Set<String> users = new HashSet<>();               // case-sensitive ids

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
        return apply(recipeId, name, ingredients, steps, "system");    // [FU3 CHANGED] + editor
    }

    /** false if the user already exists. */
    public boolean addUser(String userId) {
        return users.add(userId);
    }

    /** Same as updateRecipe, but only for registered users (any user may edit any recipe). */
    public boolean editRecipe(String userId, String recipeId, String newName, List<String> newIngredients, List<String> newSteps) {
        return users.contains(userId) && apply(recipeId, newName, newIngredients, newSteps, userId);   // [FU3 CHANGED] + editor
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

    /** [FU3 NEW] "<version>:<name>:<ingredients>:<steps>:<editor>", oldest first. */
    public List<String> versionRecipe(String recipeId) {
        Recipe r = recipes.get(recipeId);
        List<String> res = new ArrayList<>();
        if (r == null) return res;
        for (int i = 0; i < r.history.size(); i++) {
            Version v = r.history.get(i);
            res.add((i + 1) + ":" + v.name + ":" + String.join(",", v.ingredients) + ":" + String.join(",", v.steps) + ":" + v.editor);
        }
        return res;
    }

    /** [FU3 NEW] Restore a version and record the restored state as a new version by "rollback". */
    public boolean rollbackRecipe(String recipeId, int version) {
        Recipe r = recipes.get(recipeId);
        if (r == null || version < 1 || version > r.history.size()) return false;
        Version v = r.history.get(version - 1);
        return apply(recipeId, v.name, v.ingredients, v.steps, "rollback");
    }

    /** Replace a recipe's contents; the new name may only clash with the recipe itself. */
    private boolean apply(String recipeId, String name, List<String> ingredients, List<String> steps, String editor) {   // [FU3 CHANGED] + editor
        Recipe r = recipes.get(recipeId);
        String owner = idByName.get(lower(name));
        if (r == null || (owner != null && !owner.equals(recipeId))) return false;
        idByName.remove(lower(r.name));
        set(recipeId, r, name, ingredients, steps);
        r.history.add(new Version(r, editor));                       // [FU3 NEW]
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

package recipemanager;

import java.lang.reflect.Method;
import java.util.*;
import testutil.Check;

public class RecipeManagerTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        fu3();
        randomVsReference();
    }

    static List<String> L(String... s) { return new ArrayList<>(Arrays.asList(s)); }

    static void base() {
        Check.section("Recipe manager: base (CRUD)");
        steps("ex", new recipemanager.base.RecipeManager(), new Object[][]{
                {"addRecipe", "Pasta", L("noodles", "sauce"), L("boil water", "add noodles", "add sauce"), "recipe1"},
                {"addRecipe", "pasta", L("egg"), L("fry"), ""},
                {"getRecipe", "recipe1", L("Pasta", "noodles,sauce", "boil water,add noodles,add sauce")},
                {"updateRecipe", "recipe1", "Spaghetti", L("noodles", "tomato sauce"), L("boil", "mix"), true},
                {"updateRecipe", "recipe1", "spaghetti", L("noodles"), L("cook"), true},
                {"deleteRecipe", "recipe1", true},
                {"deleteRecipe", "recipe1", false},
        });
        steps("edge", new recipemanager.base.RecipeManager(), new Object[][]{
                {"getRecipe", "recipe1", L()},                                      // nothing stored
                {"updateRecipe", "recipe9", "X", L("a"), L("b"), false},            // missing recipe
                {"addRecipe", "Pasta", L("a"), L("b"), "recipe1"},
                {"addRecipe", "Soup", L("c"), L("d"), "recipe2"},
                {"updateRecipe", "recipe2", "PASTA", L("x"), L("y"), false},        // clashes with recipe1
                {"getRecipe", "recipe2", L("Soup", "c", "d")},                      // failed update changes nothing
                {"updateRecipe", "recipe1", "Spaghetti", L("a"), L("b"), true},
                {"addRecipe", "pasta", L("e"), L("f"), "recipe3"},                  // the old name is free again
                {"deleteRecipe", "recipe2", true},
                {"addRecipe", "soup", L("g"), L("h"), "recipe4"},                   // ids never reused; name reusable
                {"deleteRecipe", "recipe99", false},
                {"getRecipe", "recipe1", L("Spaghetti", "a", "b")},
        });
        Check.eq("stored lists are copies of the caller's lists", () -> {
            recipemanager.base.RecipeManager rm = new recipemanager.base.RecipeManager();
            List<String> ing = L("a", "b");
            rm.addRecipe("R", ing, L("s"));
            ing.add("changed later");
            return rm.getRecipe("recipe1");
        }, L("R", "a,b", "s"));
    }

    static void fu1() {
        Check.section("Recipe manager: FU1 (search + list)");
        steps("ex", new recipemanager.fu1.RecipeManager(), new Object[][]{
                {"addRecipe", "Pasta", L("noodles", "sauce", "salt"), L("boil", "mix", "season"), "recipe1"},
                {"addRecipe", "Salad", L("lettuce", "sauce"), L("chop", "toss"), "recipe2"},
                {"addRecipe", "Noodle Soup", L("noodles", "broth", "salt", "onion"), L("boil", "simmer"), "recipe3"},
                {"searchRecipesByIngredient", "noodles", L("recipe1", "recipe3")},
                {"listRecipes", "ingredient_count", L("recipe2", "recipe1", "recipe3")},
                {"listRecipes", "name", L("recipe3", "recipe1", "recipe2")},
                {"listRecipes", "invalid", L("recipe3", "recipe1", "recipe2")},
        });
        steps("edge", new recipemanager.fu1.RecipeManager(), new Object[][]{
                {"searchRecipesByIngredient", "salt", L()},                         // nothing stored
                {"listRecipes", "name", L()},
                {"addRecipe", "apple pie", L("Salt", "apple"), L("bake"), "recipe1"},
                {"addRecipe", "Zebra cake", L("sea salt"), L("bake"), "recipe2"},
                {"searchRecipesByIngredient", "SALT", L("recipe1")},                // case-insensitive, whole string only
                {"listRecipes", "name", L("recipe2", "recipe1")},                   // original names: 'Z' < 'a'
                {"searchRecipesByIngredient", "pepper", L()},
                {"updateRecipe", "recipe2", "Zebra cake", L("salt", "x", "y"), L("bake"), true},
                {"searchRecipesByIngredient", "salt", L("recipe1", "recipe2")},     // reflects the update
                {"deleteRecipe", "recipe1", true},
                {"searchRecipesByIngredient", "salt", L("recipe2")},                // deleted recipes excluded
                {"listRecipes", "ingredient_count", L("recipe2")},
        });
        Check.eq("id tie-break is numeric: recipe2 < recipe10", () -> {
            recipemanager.fu1.RecipeManager rm = new recipemanager.fu1.RecipeManager();
            for (int i = 1; i <= 10; i++) rm.addRecipe("r" + i, L("x"), L("s"));
            return rm.searchRecipesByIngredient("x").subList(0, 3) + " ... " + rm.listRecipes("ingredient_count").get(9);
        }, "[recipe1, recipe2, recipe3] ... recipe10");
    }

    static void fu2() {
        Check.section("Recipe manager: FU2 (users)");
        steps("ex", new recipemanager.fu2.RecipeManager(), new Object[][]{
                {"addRecipe", "Pasta", L("noodles", "sauce"), L("boil", "mix"), "recipe1"},
                {"addUser", "alice", true},
                {"addUser", "alice", false},
                {"editRecipe", "alice", "recipe1", "Spaghetti", L("noodles", "tomato"), L("boil", "toss"), true},
                {"editRecipe", "bob", "recipe1", "Pasta", L("noodles"), L("cook"), false},
                {"getRecipe", "recipe1", L("Spaghetti", "noodles,tomato", "boil,toss")},
        });
        steps("edge", new recipemanager.fu2.RecipeManager(), new Object[][]{
                {"addUser", "Alice", true},
                {"addUser", "alice", true},                                         // user ids are case-sensitive
                {"addRecipe", "A", L("a"), L("a"), "recipe1"},
                {"addRecipe", "B", L("b"), L("b"), "recipe2"},
                {"editRecipe", "alice", "recipe9", "C", L("c"), L("c"), false},     // missing recipe
                {"editRecipe", "alice", "recipe2", "a", L("c"), L("c"), false},     // name clash with recipe1
                {"editRecipe", "Alice", "recipe1", "a", L("new"), L("new"), true},  // own name, other case
                {"getRecipe", "recipe1", L("a", "new", "new")},
                {"editRecipe", "ALICE", "recipe1", "Z", L("z"), L("z"), false},     // not registered
                {"updateRecipe", "recipe2", "BB", L("b2"), L("b2"), true},          // updateRecipe needs no user
                {"listRecipes", "name", L("recipe2", "recipe1")},                   // FU1 still works
        });
    }

    static void fu3() {
        Check.section("Recipe manager: FU3 (history + rollback)");
        steps("ex", new recipemanager.fu3.RecipeManager(), new Object[][]{
                {"addRecipe", "Pasta", L("noodles", "sauce"), L("boil", "mix"), "recipe1"},
                {"addUser", "alice", true},
                {"editRecipe", "alice", "recipe1", "Spaghetti", L("noodles", "tomato"), L("boil", "toss"), true},
                {"updateRecipe", "recipe1", "Linguine", L("flat noodles", "pesto"), L("boil", "toss", "season"), true},
                {"versionRecipe", "recipe1", L("1:Spaghetti:noodles,tomato:boil,toss:alice", "2:Linguine:flat noodles,pesto:boil,toss,season:system")},
                {"rollbackRecipe", "recipe1", 1, true},
                {"versionRecipe", "recipe1", L("1:Spaghetti:noodles,tomato:boil,toss:alice", "2:Linguine:flat noodles,pesto:boil,toss,season:system",
                        "3:Spaghetti:noodles,tomato:boil,toss:rollback")},
                {"rollbackRecipe", "recipe1", 99, false},
        });
        steps("edge", new recipemanager.fu3.RecipeManager(), new Object[][]{
                {"versionRecipe", "recipe1", L()},                                  // missing recipe
                {"addRecipe", "A", L("a"), L("a"), "recipe1"},
                {"versionRecipe", "recipe1", L()},                                  // addRecipe creates no version
                {"rollbackRecipe", "recipe1", 1, false},
                {"updateRecipe", "recipe1", "A2", L("a2"), L("a2"), true},
                {"addRecipe", "B", L("b"), L("b"), "recipe2"},
                {"updateRecipe", "recipe2", "A2", L("x"), L("x"), false},           // failed update: no version
                {"versionRecipe", "recipe2", L()},
                {"rollbackRecipe", "recipe1", 0, false},
                {"rollbackRecipe", "recipe1", -1, false},
                {"updateRecipe", "recipe1", "C", L("c"), L("c"), true},
                {"updateRecipe", "recipe2", "A2", L("b"), L("b"), true},            // recipe2 now owns "A2"
                {"rollbackRecipe", "recipe1", 1, false},                            // version 1's name clashes now
                {"versionRecipe", "recipe1", L("1:A2:a2:a2:system", "2:C:c:c:system")},   // no entry for the failure
                {"rollbackRecipe", "recipe1", 2, true},                             // restoring its own name is fine
                {"rollbackRecipe", "recipe1", 3, true},                             // roll back to a rollback
                {"versionRecipe", "recipe1", L("1:A2:a2:a2:system", "2:C:c:c:system", "3:C:c:c:rollback", "4:C:c:c:rollback")},
                {"deleteRecipe", "recipe1", true},
                {"versionRecipe", "recipe1", L()},                                  // deleted = non-existent
                {"rollbackRecipe", "recipe1", 1, false},
        });
        steps("names with ':' round-trip", new recipemanager.fu3.RecipeManager(), new Object[][]{
                {"addRecipe", "x", L("a"), L("b"), "recipe1"},
                {"updateRecipe", "recipe1", "Soup: v2", L("a"), L("b"), true},
                {"updateRecipe", "recipe1", "y", L("c"), L("d"), true},
                {"rollbackRecipe", "recipe1", 1, true},
                {"getRecipe", "recipe1", L("Soup: v2", "a", "b")},
        });
    }

    static void steps(String label, Object target, Object[][] steps) {
        for (Object[] s : steps) {
            Object[] args = Arrays.copyOfRange(s, 1, s.length - 1);
            Check.eq(label + ": " + s[0] + Arrays.deepToString(args), () -> call(target, (String) s[0], args), s[s.length - 1]);
        }
    }

    static Object call(Object target, String method, Object[] args) {
        for (Method m : target.getClass().getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                try {
                    return m.invoke(target, args);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause() instanceof RuntimeException ? (RuntimeException) e.getCause() : new RuntimeException(e.getCause());
                } catch (IllegalAccessException e) {
                    throw new RuntimeException(e);
                }
            }
        }
        throw new IllegalArgumentException("no method " + method + "/" + args.length + " on " + target.getClass().getName());
    }

    // ------------------------------------------------------------------------------------------
    // Random streams vs a naive reference: a flat list of records scanned linearly for everything,
    // history kept as the final strings.
    // ------------------------------------------------------------------------------------------

    public static class Ref {
        static class Rec { String id, name; List<String> ing, steps; List<String> hist = new ArrayList<>(); List<Object[]> states = new ArrayList<>(); }
        final List<Rec> live = new ArrayList<>();
        final List<String> users = new ArrayList<>();
        int created = 0;

        Rec find(String id) { for (Rec r : live) if (r.id.equals(id)) return r; return null; }
        boolean nameTaken(String name, String except) {
            for (Rec r : live) if (r.name.equalsIgnoreCase(name) && !r.id.equals(except)) return true;
            return false;
        }

        public String addRecipe(String name, List<String> ing, List<String> steps) {
            if (nameTaken(name, null)) return "";
            Rec r = new Rec();
            r.id = "recipe" + (++created); r.name = name; r.ing = new ArrayList<>(ing); r.steps = new ArrayList<>(steps);
            live.add(r);
            return r.id;
        }
        public List<String> getRecipe(String id) {
            Rec r = find(id);
            return r == null ? List.of() : List.of(r.name, String.join(",", r.ing), String.join(",", r.steps));
        }
        boolean change(String id, String name, List<String> ing, List<String> steps, String editor) {
            Rec r = find(id);
            if (r == null || nameTaken(name, id)) return false;
            r.name = name; r.ing = new ArrayList<>(ing); r.steps = new ArrayList<>(steps);
            r.hist.add((r.hist.size() + 1) + ":" + name + ":" + String.join(",", ing) + ":" + String.join(",", steps) + ":" + editor);
            r.states.add(new Object[]{name, new ArrayList<>(ing), new ArrayList<>(steps)});
            return true;
        }
        public boolean updateRecipe(String id, String name, List<String> ing, List<String> steps) { return change(id, name, ing, steps, "system"); }
        public boolean deleteRecipe(String id) { return live.remove(find(id)); }
        public List<String> searchRecipesByIngredient(String ing) {
            List<Rec> m = new ArrayList<>();
            for (Rec r : live) for (String x : r.ing) if (x.toLowerCase().equals(ing.toLowerCase())) { m.add(r); break; }
            m.sort(Comparator.<Rec>comparingInt(r -> r.ing.size()).thenComparingInt(r -> Integer.parseInt(r.id.substring(6))));
            List<String> res = new ArrayList<>();
            for (Rec r : m) res.add(r.id);
            return res;
        }
        public List<String> listRecipes(String sortBy) {
            List<Rec> m = new ArrayList<>(live);
            Comparator<Rec> byId = Comparator.comparingInt(r -> Integer.parseInt(r.id.substring(6)));
            m.sort(sortBy.equals("ingredient_count") ? Comparator.<Rec>comparingInt(r -> r.ing.size()).thenComparing(byId)
                    : Comparator.<Rec, String>comparing(r -> r.name).thenComparing(byId));
            List<String> res = new ArrayList<>();
            for (Rec r : m) res.add(r.id);
            return res;
        }
        public boolean addUser(String u) { if (users.contains(u)) return false; users.add(u); return true; }
        public boolean editRecipe(String u, String id, String name, List<String> ing, List<String> steps) {
            return users.contains(u) && change(id, name, ing, steps, u);
        }
        public List<String> versionRecipe(String id) { Rec r = find(id); return r == null ? List.of() : new ArrayList<>(r.hist); }
        @SuppressWarnings("unchecked")
        public boolean rollbackRecipe(String id, int v) {
            Rec r = find(id);
            if (r == null || v < 1 || v > r.states.size()) return false;
            Object[] s = r.states.get(v - 1);
            return change(id, (String) s[0], (List<String>) s[1], (List<String>) s[2], "rollback");
        }
    }

    static void randomVsReference() {
        Check.section("Recipe manager: random operation streams vs reference");
        String[][] ops = {
                {"addRecipe", "getRecipe", "updateRecipe", "deleteRecipe"},
                {"addRecipe", "getRecipe", "updateRecipe", "deleteRecipe", "searchRecipesByIngredient", "listRecipes"},
                {"addRecipe", "getRecipe", "updateRecipe", "deleteRecipe", "searchRecipesByIngredient", "listRecipes", "addUser", "editRecipe"},
                {"addRecipe", "getRecipe", "updateRecipe", "deleteRecipe", "searchRecipesByIngredient", "listRecipes", "addUser", "editRecipe",
                        "versionRecipe", "rollbackRecipe"},
        };
        String[] names = {"base", "FU1", "FU2", "FU3"};
        Random rnd = new Random(41);
        int cases = 600;
        for (int v = 0; v < 4; v++) {
            int mismatches = 0;
            String first = null;
            for (int it = 0; it < cases; it++) {
                Object rm = v == 0 ? new recipemanager.base.RecipeManager() : v == 1 ? new recipemanager.fu1.RecipeManager()
                        : v == 2 ? new recipemanager.fu2.RecipeManager() : new recipemanager.fu3.RecipeManager();
                Ref ref = new Ref();
                StringBuilder log = new StringBuilder();
                for (int step = 0; step < 30; step++) {
                    String op = ops[v][rnd.nextInt(ops[v].length)];
                    Object[] args = randomArgs(op, rnd);
                    Object exp = call(ref, op, args);
                    log.append("  ").append(op).append(Arrays.deepToString(args)).append(" -> expected ").append(exp).append('\n');
                    Check.Outcome got = Check.attempt(() -> call(rm, op, args));
                    if (!got.matches(exp)) {
                        if (mismatches++ == 0) first = log + "  got: " + got;
                        break;
                    }
                }
            }
            String name = names[v] + ": random operation streams";
            if (mismatches == 0) Check.eq(name, 0, 0);
            else Check.fail(name, mismatches + " of " + cases + " random streams went wrong. First one:\n" + first);
        }
    }

    static Object[] randomArgs(String op, Random rnd) {
        String[] recipeNames = {"Pasta", "pasta", "Soup", "SOUP", "Cake", "Pie"};
        String[] ingredients = {"salt", "Salt", "sea salt", "egg", "flour"};
        String[] userIds = {"alice", "Alice", "bob"};
        String id = "recipe" + (1 + rnd.nextInt(6)), name = recipeNames[rnd.nextInt(recipeNames.length)];
        List<String> ing = new ArrayList<>(), st = new ArrayList<>();
        for (int i = 0, n = 1 + rnd.nextInt(3); i < n; i++) ing.add(ingredients[rnd.nextInt(ingredients.length)]);
        for (int i = 0, n = 1 + rnd.nextInt(2); i < n; i++) st.add("step" + rnd.nextInt(3));
        switch (op) {
            case "addRecipe": return new Object[]{name, ing, st};
            case "getRecipe": case "deleteRecipe": case "versionRecipe": return new Object[]{id};
            case "updateRecipe": return new Object[]{id, name, ing, st};
            case "searchRecipesByIngredient": return new Object[]{ingredients[rnd.nextInt(ingredients.length)]};
            case "listRecipes": return new Object[]{rnd.nextBoolean() ? "ingredient_count" : rnd.nextBoolean() ? "name" : "other"};
            case "addUser": return new Object[]{userIds[rnd.nextInt(3)]};
            case "editRecipe": return new Object[]{userIds[rnd.nextInt(3)], id, name, ing, st};
            default: return new Object[]{id, rnd.nextInt(6) - 1};
        }
    }
}

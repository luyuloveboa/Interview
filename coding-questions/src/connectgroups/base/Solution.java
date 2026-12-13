package connectgroups.base;

import java.util.*;

public class Solution {
    private final Random rnd;

    public Solution() { this(new Random()); }

    public Solution(Random rnd) { this.rnd = rnd; }

    /**
     * Uniform over all concrete edge sets. Treat group i as a vertex of weight s_i (its size). A concrete edge set
     * = a group tree T plus one endpoint per side of each edge, so T has prod s_i^deg_i concrete versions.
     * Generalized Cayley: sum over trees of prod s_i^deg_i = prod s_i * N^(K-2), and in Prüfer terms that weight is
     * prod s_i * prod over code entries of s_entry. So: draw each Prüfer entry independently with P(i) = s_i / N
     * (= the group of a uniformly random node), decode it, then pick each endpoint uniformly in its group.
     * Every outcome then has probability 1 / (prod s_i * N^(K-2)). O(N + K log K).
     */
    public List<List<Integer>> connectGroups(List<List<Integer>> groups) {
        int k = groups.size();
        List<List<Integer>> edges = new ArrayList<>();
        if (k == 1) return edges;
        List<Integer> owner = new ArrayList<>();                     // owner.get(node index) = its group
        for (int i = 0; i < k; i++) for (int j = 0; j < groups.get(i).size(); j++) owner.add(i);
        int[] code = new int[k - 2], degree = new int[k];
        Arrays.fill(degree, 1);
        for (int i = 0; i < k - 2; i++) {
            int group = owner.get(rnd.nextInt(owner.size()));        // group of a uniformly random node: P = s_i / N
            code[i] = group;
            degree[group]++;
        }
        PriorityQueue<Integer> leaves = new PriorityQueue<>();      // standard Prüfer decoding: smallest leaf first
        for (int i = 0; i < k; i++) if (degree[i] == 1) leaves.add(i);
        for (int c : code) {
            edges.add(edge(groups, leaves.poll(), c));
            if (--degree[c] == 1) leaves.add(c);
        }
        edges.add(edge(groups, leaves.poll(), leaves.poll()));
        return edges;
    }

    private List<Integer> edge(List<List<Integer>> groups, int a, int b) {
        List<Integer> ga = groups.get(a), gb = groups.get(b);
        return Arrays.asList(ga.get(rnd.nextInt(ga.size())), gb.get(rnd.nextInt(gb.size())));
    }
}

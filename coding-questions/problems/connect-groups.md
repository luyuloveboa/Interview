# Connect Groups (uniform random concrete edge set)

You are given `K` disjoint groups of node IDs. Return `K-1` cross-group edges that join all the groups into a tree, with every valid **concrete** edge set equally likely. Here a "concrete" edge set is defined by the actual node pairs, not just by which groups they join.

## Solution: Prüfer code with weighted entries
- **Counting:** treat group `i` as a vertex with weight `s_i`, its size. A group tree `T` has `∏ s_i^deg_i` concrete versions, because each tree edge picks one node on each side.
- **Generalized Cayley formula:** summing over all trees gives `∑_T ∏ s_i^deg_i = ∏ s_i · N^(K-2)`, where `N` is the total number of nodes.
- **Why Prüfer codes help:** in a Prüfer code, vertex `i` appears `deg_i − 1` times. So the weight of a tree factors into one `s` term per code entry, apart from the constant `∏ s_i`.
- **The algorithm:**
  1. Draw each of the `K-2` code entries independently with `P(i) = s_i / N`. That is the same as taking the group of a uniformly random node.
  2. Decode the code into a group tree (smallest leaf first, using a heap).
  3. For each group-tree edge, pick each endpoint uniformly within its group.
- **Why it's uniform:**
  - `P(T) = ∏ s_i^(deg_i−1) / N^(K-2)`.
  - `P(endpoints | T) = 1 / ∏ s_i^deg_i`.
  - Their product is `1 / (∏ s_i · N^(K-2))`, the same for every outcome.
- **Complexity:** O(N + K log K).

## Pitfalls
- Picking a uniform random group tree and then random endpoints is **not** uniform. A star centred on a big group has more concrete versions, so it must be picked more often.
- Edge cases: with `K = 1`, return `[]`. With `K = 2`, the code is empty and the single edge comes from the two remaining leaves.

## Tests
- Each uniformity test enumerates every valid edge set by brute force, then checks two things:
  - the sampler hits exactly that set;
  - every outcome's count is within 5σ of the mean.
- Cases include 8, 36, 4, 16, 768 and 1029 outcomes, and every count matches `∏ s_i · N^(K-2)`.

---

# 详细讲解（中文）

## 完整代码

```java
public List<List<Integer>> connectGroups(List<List<Integer>> groups) {
    int k = groups.size();
    List<List<Integer>> edges = new ArrayList<>();
    if (k == 1) return edges;
    List<Integer> owner = new ArrayList<>();                 // owner.get(节点下标) = 它所属的组
    for (int i = 0; i < k; i++) for (int j = 0; j < groups.get(i).size(); j++) owner.add(i);
    int[] code = new int[k - 2], degree = new int[k];
    Arrays.fill(degree, 1);
    for (int i = 0; i < k - 2; i++) {
        int group = owner.get(rnd.nextInt(owner.size()));   // group of a uniformly random node: P = s_i / N
        code[i] = group;
        degree[group]++;
    }
    PriorityQueue<Integer> leaves = new PriorityQueue<>();  // 标准 Prüfer 解码：每次取最小的叶子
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
```

## 核心思路

把每个组看成一个大顶点，问题就变成在 K 个顶点上随机选一棵生成树。代码靠两个事实。

**1. 一棵组级树对应多个具体边集。** 树里组 A 和组 B 相连时，具体的边可以是 `|A|·|B|` 对节点中的任意一对。所以组 `i` 的度为 `deg_i` 时，这棵组级树对应 `∏ s_i^deg_i` 种具体边集（`s_i` 是组的大小）。要让每个具体边集等概率，选组级树的概率必须和这个数成正比，不能均匀选树。

**2. Prüfer 序列让这个加权很容易做。** K 个带标号顶点上的每棵树都唯一对应一个长度为 K−2 的 Prüfer 序列，而且顶点 `i` 在序列里恰好出现 `deg_i − 1` 次。所以：

```
∏ s_i^deg_i  =  (∏ s_i)  ×  ∏（序列中每一项的 s 值）
```

第一个因子对所有树都一样。只要序列每一项都独立地以概率 `s_i / N` 抽取（N 为节点总数），每棵树的权重就正好对。

## 逐段解释

- **`if (k == 1) return edges;`**：只有一个组时已经连通，不需要加边。
- **`owner` 列表**：每个节点占一格，格子里存它的组号。`[[1],[2,3],[4,5,6]]` 得到 `[0, 1, 1, 2, 2, 2]`。随机选一格，得到组 `i` 的概率就是 `s_i / N`。
- **第一步：抽 Prüfer 序列**（`for (int i = 0; i < k - 2; i++)` 循环）
  - `group` 是随机选中的节点所在的组，作为序列的下一项。
  - `degree[group]++`：每个组在树中的最终度数 = 1 + 它在序列中出现的次数。
- **第二步：解码成组级树**（标准 Prüfer 解码）
  - 度为 1 的组是当前的叶子，放进小根堆。
  - 对序列中每一项 `c`：把最小的叶子连到 `c`，这个叶子用掉了；`c` 剩下要连的边少一条，度降到 1 时变成叶子。
  - 序列用完后恰好剩两个叶子，最后一条边把它们连起来。
  - 每次取编号**最小**的叶子，解码才是编码的严格逆过程：一个序列对应一棵树，一棵树也只来自一个序列。
- **第三步：`edge()` 选端点**：每条组级边在两边各随机选一个节点。

## 图解：例子 2 `[[5,6],[7],[8,9],[10,11,12]]`

K = 4（G0..G3，大小 2、1、2、3），N = 8，序列长度 K−2 = 2。

```
① 抽序列：随机选节点，取它的组（2 次）

   节点   5    6    7   [8]   9  [10]  11   12
   组    G0   G0   G1  [G2]  G2  [G3]  G3   G3
   先选中 10 → G3，再选中 8 → G2       code = [G3, G2]
   度数 = 1 + 出现次数：G0=1, G1=1, G2=2, G3=2

② 解码：每一项连上当前最小的叶子

   第 1 项 G3：叶子 {G0, G1}，最小 G0 连 G3     G3 度降为 1 → 变成叶子
   第 2 项 G2：叶子 {G1, G3}，最小 G1 连 G2     G2 度降为 1 → 变成叶子
   序列用完：  剩下 {G2, G3}，直接相连

   组级树：G0 ── G3 ── G2 ── G1

③ 每条组级边：两端各随机挑一个节点

   G0{5,6} ──6–10── G3{10,11,12} ──12–9── G2{8,9} ──8–7── G1{7}

   结果：[[6,10], [12,9], [8,7]]
   2 项序列 → 2 条边，再加最后 1 条 = 3 = K−1 条边
```

## 为什么序列长度是 K − 2

1. **边的数量对得上。** K 个顶点的树恰好有 K − 1 条边。解码时序列每一项产生一条边，共 K − 2 条；序列用完后总是恰好剩两个叶子，必须连最后一条。K − 2 + 1 = K − 1。
2. **最后一条边不需要随机信息。** 前 K − 2 步每步用掉一个叶子，最后只剩两个顶点，它们的连接是确定的，所以序列里不需要为它留位置。
3. **序列和树一一对应。** 长度 K − 2、每项 K 种取值的序列共 K^(K−2) 个，正好等于 K 个带标号顶点上的生成树数量（Cayley 公式）。短一项不够区分所有树，长一项会有多个序列对应同一棵树。
4. **和代码的对应：**
   - `new int[k - 2]` 是序列本身，抽 K − 2 次。
   - `for (int c : code)` 产生 K − 2 条边。
   - 循环外的 `edges.add(edge(groups, leaves.poll(), leaves.poll()))` 是最后一条。
   - K = 2 时序列长度为 0，循环不执行，直接连剩下的两个组；K = 1 时没有边，开头就返回。

## 为什么每个结果等概率

任取一个具体边集：

- 抽到这棵组级树的概率：`∏ (s_i/N)^(deg_i − 1)` = `∏ s_i^(deg_i−1) / N^(K−2)`。
- 抽到这组端点的概率：每条组级边 `(a, b)` 是 `1/(s_a·s_b)`，全部相乘是 `1 / ∏ s_i^deg_i`。
- 两者相乘：`1 / (∏ s_i · N^(K−2))`。

这个值和树的形状无关，所以每个结果等概率，而且正好是 1 除以合法边集总数。例 1 `[[1],[2,3],[4,5,6]]` 总数是 `1·2·3 · 6¹ = 36`，每个结果概率 1/36；测试用暴力枚举验证了这一点。

**复杂度：** 构建 `owner` O(N)，堆操作 O(K log K)。

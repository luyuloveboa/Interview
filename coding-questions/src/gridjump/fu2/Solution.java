package gridjump.fu2;

import java.util.*;

public class Solution {
    /**
     * f[i][j][r] = best score from (i, j) to the bottom row with at most r special jumps left, including
     * board[i][j]. Filled bottom-up: each cell takes the best of (i+1, j-1 / j / j+1) and, if r > 0, (i+2, j)
     * with r-1. A jump moves 2 rows, so at most (N-1)/2 jumps can ever be used: K is capped there.
     */
    public int maxScore(int[][] board, int p, int K) {
        return table(board, K)[0][p][Math.min(K, (board.length - 1) / 2)];
    }

    /** Walk the table from (0, p): at each step take any move that achieves the optimum. */
    public List<int[]> maxPath(int[][] board, int p, int K) {
        int n = board.length, m = board[0].length;
        int[][][] f = table(board, K);
        int i = 0, j = p, r = Math.min(K, (n - 1) / 2);
        List<int[]> path = new ArrayList<>(List.of(new int[]{0, p}));
        while (i < n - 1) {
            int need = f[i][j][r] - board[i][j];                     // what the rest of the path must score
            int ni = -1, nj = -1;
            for (int d = -1; d <= 1 && ni < 0; d++)
                if (j + d >= 0 && j + d < m && f[i + 1][j + d][r] == need) { ni = i + 1; nj = j + d; }
            if (ni < 0) { ni = i + 2; nj = j; r--; }                // then the jump must be the optimal move
            i = ni;
            j = nj;
            path.add(new int[]{i, j});
        }
        return path;
    }

    /**
     * [FU2 NEW] Number of distinct optimal paths. cnt(i, j, r) = sum of cnt(next) over the moves that achieve
     * f(i, j, r); different moves give different coordinate sequences, so nothing is counted twice.
     * Returns int, so the count is assumed to fit (an all-tied 200 x 200 grid would have ~3^199 paths);
     * Math.addExact throws ArithmeticException if it doesn't, instead of silently wrapping.
     * Only rows i+1 and i+2 are needed, so 3 rows are kept.
     */
    public int countMaxPaths(int[][] board, int p, int K) {
        int n = board.length, m = board[0].length, k = Math.min(K, (n - 1) / 2);
        int[][][] f = table(board, K);
        int[][][] cnt = new int[3][m][k + 1];                       // row i lives in cnt[i % 3]
        for (int i = n - 1; i >= 0; i--)
            for (int j = 0; j < m; j++)
                for (int r = 0; r <= k; r++) {
                    if (i == n - 1) { cnt[i % 3][j][r] = 1; continue; }
                    int need = f[i][j][r] - board[i][j];
                    int c = 0;
                    for (int d = -1; d <= 1; d++)
                        if (j + d >= 0 && j + d < m && f[i + 1][j + d][r] == need) c = Math.addExact(c, cnt[(i + 1) % 3][j + d][r]);
                    if (r > 0 && i + 2 < n && f[i + 2][j][r - 1] == need) c = Math.addExact(c, cnt[(i + 2) % 3][j][r - 1]);
                    cnt[i % 3][j][r] = c;
                }
        return cnt[0][p][k];
    }

    static int[][][] table(int[][] board, int K) {
        int n = board.length, m = board[0].length, k = Math.min(K, (n - 1) / 2);
        int[][][] f = new int[n][m][k + 1];
        for (int i = n - 1; i >= 0; i--)
            for (int j = 0; j < m; j++)
                for (int r = 0; r <= k; r++) {
                    if (i == n - 1) { f[i][j][r] = board[i][j]; continue; }
                    int best = Integer.MIN_VALUE;                    // "straight down" always exists
                    for (int d = -1; d <= 1; d++)
                        if (j + d >= 0 && j + d < m) best = Math.max(best, f[i + 1][j + d][r]);
                    if (r > 0 && i + 2 < n) best = Math.max(best, f[i + 2][j][r - 1]);
                    f[i][j][r] = board[i][j] + best;
                }
        return f;
    }
}

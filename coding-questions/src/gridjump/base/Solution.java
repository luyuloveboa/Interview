package gridjump.base;

public class Solution {
    /**
     * f[i][j][r] = best score from (i, j) to the bottom row with at most r special jumps left, including
     * board[i][j]. Filled bottom-up: each cell takes the best of (i+1, j-1 / j / j+1) and, if r > 0, (i+2, j)
     * with r-1. A jump moves 2 rows, so at most (N-1)/2 jumps can ever be used: K is capped there.
     */
    public int maxScore(int[][] board, int p, int K) {
        return table(board, K)[0][p][Math.min(K, (board.length - 1) / 2)];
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

package labeling.fu1;

import java.util.*;

public class Scheduler {
    /**
     * Task by task: task t(j+1) is labeled by every human, for j = 0..k-1. Each human then has k assignments on
     * k distinct tasks; k <= totalTask, so a schedule always exists (k = 0: the empty schedule is valid).
     *
     * [FU1 NEW] Model for (task j, human h) = (h + j) mod M. In every prefix:
     *   - task j's uses (humans 0, 1, 2, ...) cycle through models j, j+1, ... -> counts differ by at most 1;
     *   - human h's uses (tasks 0, 1, 2, ...) cycle through models h, h+1, ... -> counts differ by at most 1.
     */
    public List<List<String>> schedule(int totalTask, int totalModel, int totalHuman, int k) {
        List<List<String>> res = new ArrayList<>();
        for (int j = 0; j < k; j++)
            for (int h = 0; h < totalHuman; h++)
                res.add(List.of("t" + (j + 1), "m" + ((h + j) % totalModel + 1), "h" + (h + 1)));   // [FU1 CHANGED]
        return res;
    }
}

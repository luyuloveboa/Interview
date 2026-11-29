package labeling.base;

import java.util.*;

public class Scheduler {
    /**
     * Task by task: task t(j+1) is labeled by every human, for j = 0..k-1. Each human then has k assignments on
     * k distinct tasks; k <= totalTask, so a schedule always exists (k = 0: the empty schedule is valid).
     */
    public List<List<String>> schedule(int totalTask, int totalModel, int totalHuman, int k) {
        List<List<String>> res = new ArrayList<>();
        for (int j = 0; j < k; j++)
            for (int h = 0; h < totalHuman; h++)
                res.add(List.of("t" + (j + 1), "m1", "h" + (h + 1)));
        return res;
    }
}

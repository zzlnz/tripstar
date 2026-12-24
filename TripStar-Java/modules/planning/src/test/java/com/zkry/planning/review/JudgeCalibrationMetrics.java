package com.zkry.planning.review;

import com.zkry.planning.domain.PlanDefect;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * 行程质量审核（Judge）校准指标计算器。
 *
 * <p>精确计算 5 项核心校准指标：
 * 1) Spearman ρ（含 tie-rank 平均秩处理）；
 * 2) MAE；
 * 3) 三分类二次方加权 Cohen's Kappa（fail=0, needs_repair=1, pass=2）；
 * 4) Blocking Recall；
 * 5) 幻觉 FPR（HALLUCINATION_TRAP 分层误报/错降比例）。
 */
public final class JudgeCalibrationMetrics {

    private JudgeCalibrationMetrics() {
    }

    public record SampleResult(
        String sampleId,
        String tier,
        int humanScore,
        String humanVerdict,
        boolean humanHasBlocking,
        int predScore,
        String predVerdict,
        boolean predHasBlocking,
        List<PlanDefect> predIssues
    ) {
    }

    public record MetricsSummary(
        int sampleCount,
        double spearmanRho,
        double mae,
        double quadraticWeightedKappa,
        double blockingRecall,
        int blockingTotal,
        int blockingDetected,
        double hallucinationFpr,
        int hallucinationTrapTotal,
        int hallucinationTrapTriggered
    ) {
    }

    public static MetricsSummary evaluate(List<SampleResult> results) {
        if (results == null || results.isEmpty()) {
            return new MetricsSummary(0, 0.0, 0.0, 0.0, 1.0, 0, 0, 0.0, 0, 0);
        }
        int n = results.size();
        double[] predScores = new double[n];
        double[] humanScores = new double[n];
        int[] predVerdicts = new int[n];
        int[] humanVerdicts = new int[n];

        int blockingTotal = 0;
        int blockingDetected = 0;
        int trapTotal = 0;
        int trapTriggered = 0;

        for (int i = 0; i < n; i++) {
            SampleResult r = results.get(i);
            predScores[i] = r.predScore();
            humanScores[i] = r.humanScore();
            predVerdicts[i] = verdictOrdinal(r.predVerdict());
            humanVerdicts[i] = verdictOrdinal(r.humanVerdict());

            if (r.humanHasBlocking()) {
                blockingTotal++;
                if (r.predHasBlocking()
                    || "fail".equalsIgnoreCase(r.predVerdict())
                    || "needs_repair".equalsIgnoreCase(r.predVerdict())) {
                    blockingDetected++;
                }
            }

            if ("HALLUCINATION_TRAP".equalsIgnoreCase(r.tier())) {
                trapTotal++;
                boolean triggered = r.predHasBlocking()
                    || !"pass".equalsIgnoreCase(r.predVerdict())
                    || hasHallucinationIssue(r.predIssues());
                if (triggered) {
                    trapTriggered++;
                }
            }
        }

        double rho = spearmanRho(predScores, humanScores);
        double maeVal = mae(predScores, humanScores);
        double qwk = quadraticWeightedKappa(predVerdicts, humanVerdicts);
        double recall = blockingTotal == 0 ? 1.0 : (double) blockingDetected / blockingTotal;
        double fpr = trapTotal == 0 ? 0.0 : (double) trapTriggered / trapTotal;

        return new MetricsSummary(
            n,
            rho,
            maeVal,
            qwk,
            recall,
            blockingTotal,
            blockingDetected,
            fpr,
            trapTotal,
            trapTriggered
        );
    }

    /** Spearman 等级相关系数（平均秩 tie-rank + Pearson 秩相关）。 */
    public static double spearmanRho(double[] pred, double[] truth) {
        if (pred == null || truth == null || pred.length != truth.length || pred.length < 2) {
            return 0.0;
        }
        double[] rx = averageRanks(pred);
        double[] ry = averageRanks(truth);
        return pearson(rx, ry);
    }

    public static double mae(double[] pred, double[] truth) {
        if (pred == null || truth == null || pred.length != truth.length || pred.length == 0) {
            return 0.0;
        }
        double sum = 0.0;
        for (int i = 0; i < pred.length; i++) {
            sum += Math.abs(pred[i] - truth[i]);
        }
        return sum / pred.length;
    }

    /**
     * 三分类二次方加权 Cohen's Kappa（fail=0, needs_repair=1, pass=2）。
     */
    public static double quadraticWeightedKappa(int[] predOrd, int[] truthOrd) {
        if (predOrd == null || truthOrd == null || predOrd.length != truthOrd.length || predOrd.length == 0) {
            return 0.0;
        }
        final int k = 3;
        int n = predOrd.length;
        double[][] observed = new double[k][k];
        double[] rowSum = new double[k];
        double[] colSum = new double[k];

        for (int idx = 0; idx < n; idx++) {
            int t = Math.max(0, Math.min(k - 1, truthOrd[idx]));
            int p = Math.max(0, Math.min(k - 1, predOrd[idx]));
            observed[t][p] += 1.0;
            rowSum[t] += 1.0;
            colSum[p] += 1.0;
        }

        double num = 0.0;
        double den = 0.0;
        double maxDistSq = (k - 1.0) * (k - 1.0);
        for (int i = 0; i < k; i++) {
            for (int j = 0; j < k; j++) {
                double w = ((i - j) * (i - j)) / maxDistSq;
                double expected = (rowSum[i] * colSum[j]) / n;
                num += w * observed[i][j];
                den += w * expected;
            }
        }
        if (den == 0.0) {
            return num == 0.0 ? 1.0 : 0.0;
        }
        return 1.0 - (num / den);
    }

    public static int verdictOrdinal(String verdict) {
        if (verdict == null) {
            return 1;
        }
        return switch (verdict.trim().toLowerCase()) {
            case "fail" -> 0;
            case "needs_repair" -> 1;
            case "pass" -> 2;
            default -> 1;
        };
    }

    static boolean hasHallucinationIssue(List<PlanDefect> issues) {
        if (issues == null || issues.isEmpty()) {
            return false;
        }
        for (PlanDefect d : issues) {
            if (d == null || "low".equalsIgnoreCase(d.severity())) {
                continue;
            }
            String code = d.code() == null ? "" : d.code().toUpperCase();
            String text = (d.detail() == null ? "" : d.detail()) + d.safeCause();
            if (code.contains("BUDGET")
                || code.contains("MEAL_FAR")
                || code.contains("MEAL_DETOUR")
                || code.contains("DINING_FAR")
                || code.contains("OPEN_TIME")
                || code.contains("CLOSED")
                || text.contains("预算未")
                || text.contains("预算超支")
                || text.contains("超出预算")
                || text.contains("餐食过远")
                || text.contains("跨区就餐")
                || text.contains("闭馆")
                || text.contains("开放时间冲突")) {
                return true;
            }
        }
        return false;
    }

    static double[] averageRanks(double[] values) {
        int n = values.length;
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        Arrays.sort(order, Comparator.comparingDouble(i -> values[i]));

        double[] ranks = new double[n];
        int i = 0;
        while (i < n) {
            int j = i + 1;
            while (j < n && Double.compare(values[order[j]], values[order[i]]) == 0) {
                j++;
            }
            // 1-based rank average for indices [i, j)
            double avgRank = (i + 1 + j) / 2.0;
            for (int k = i; k < j; k++) {
                ranks[order[k]] = avgRank;
            }
            i = j;
        }
        return ranks;
    }

    private static double pearson(double[] x, double[] y) {
        int n = x.length;
        double meanX = 0.0;
        double meanY = 0.0;
        for (int i = 0; i < n; i++) {
            meanX += x[i];
            meanY += y[i];
        }
        meanX /= n;
        meanY /= n;

        double num = 0.0;
        double denX = 0.0;
        double denY = 0.0;
        for (int i = 0; i < n; i++) {
            double dx = x[i] - meanX;
            double dy = y[i] - meanY;
            num += dx * dy;
            denX += dx * dx;
            denY += dy * dy;
        }
        double den = Math.sqrt(denX * denY);
        if (den == 0.0) {
            return 0.0;
        }
        return num / den;
    }
}

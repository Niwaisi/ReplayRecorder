package com.example.replayrecorder;

import java.util.function.BooleanSupplier;

/** 失敗した処理を、間隔を置いて、最大回数までやり直すための部品。 */
final class Retry {

    private Retry() {
    }

    interface Task<T> {
        T run() throws Exception;
    }

    interface FailureListener {
        /** 1回失敗するたびに呼ばれる。attempt は何回目の試行か(1始まり) */
        void onFailure(int attempt, int maxAttempts, Exception e);
    }

    /**
     * task を最大 maxAttempts 回(最初の1回を含む)まで実行する。
     * 例外が出たら失敗とみなし、delayMs 待ってからやり直す。
     *
     * @param canContinue 各試行の前に確認する。false を返したら、残りの試行はせずに打ち切る
     * @return 成功したときの task の結果。全て失敗した、または打ち切られた場合は null
     */
    static <T> T run(int maxAttempts, long delayMs, BooleanSupplier canContinue,
                     Task<T> task, FailureListener listener) {
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (!canContinue.getAsBoolean()) {
                return null;
            }

            try {
                return task.run();
            } catch (Exception e) {
                listener.onFailure(attempt, maxAttempts, e);
            }

            if (attempt < maxAttempts && delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        return null;
    }
}

package net.prason.xaeronav.client;

/**
 * 長距離ルートの地図を読んだあとで、始点の周りの地図が届いたかを見分ける。
 *
 * <p>離れた所へ移った直後（瞬間移動・ポータル・復活）は、Xaeroがプレイヤーの周りを読み始めるまで1〜4秒かかる。
 * その間は{@code XaeroMapReader.RegionStats}の{@code pendingLoad}も{@code loading}も0になりうるので、待ち数では
 * 「まだ欠けている」と分からない。読めたセルが実際に増えたかで判断する。
 *
 * <p>メインスレッド専用。
 */
final class SurroundingMapWatch {

    /** 始点の周りとして数える範囲（チャンク）。長距離ルートの地図は始点からこれだけの余白を必ず含む。 */
    static final int RADIUS_CHUNKS = 32;

    /**
     * 届いたとみなす増え方の下限（セル）。歩いて新しいチャンクが描かれるだけでも少しずつ増えるので、リージョン
     * （1024セル）が届いたときのまとまった増え方だけを拾う。
     */
    private static final int MIN_GAIN_CELLS = 128;

    /** 1回の読み取りについて見直す回数。長距離ルートの引き直しと同じ約3秒間隔なので、約12秒で諦める。 */
    private static final int CHECKS = 4;

    private int knownAtRead;
    private int checksLeft;

    /** 長距離ルートの地図を読んだ。{@code known}はそのとき始点の周りで読めたセルの数。 */
    void onRead(int known) {
        knownAtRead = known;
        checksLeft = CHECKS;
    }

    void reset() {
        checksLeft = 0;
    }

    /** まだ見直す回数が残っているか。残っていなければ地図を読まなくてよい。 */
    boolean watching() {
        return checksLeft > 0;
    }

    /** いま始点の周りで読めるセルの数を渡す。引き直すだけ増えていれば{@code true}。 */
    boolean arrived(int known) {
        checksLeft--;
        return known - knownAtRead >= Math.max(MIN_GAIN_CELLS, knownAtRead / 4);
    }
}

package net.prason.xaeronav.config;

/**
 * 経路探索の重さと質の釣り合い。どのモードでも航法グラフの窓の広さ・窓の外の推定・見直しは同じで、大局（どちらへ向かうか）は
 * 変わらない。変わるのは歩きながら航法グラフを組み直す頻度と並列度だけ——細部（数ブロックの寄り道）が組み直しの遅れぶん粗くなる。
 *
 * <p>中身の数字は{@code NavGraphGuide}にある。
 */
public enum RoutingMode {
    /** 起動したPCのスレッド数で下の3つから選ぶ（{@link #resolved}）。 */
    AUTO("gui.xaeronav.config.routing_mode.auto"),
    /** 8ブロック歩くごとに組み直す。 */
    QUALITY("gui.xaeronav.config.routing_mode.quality"),
    /** 48ブロックごと。 */
    BALANCED("gui.xaeronav.config.routing_mode.balanced"),
    /** 96ブロックごと、組み直しは1スレッド。 */
    LIGHT("gui.xaeronav.config.routing_mode.light");

    /**
     * 自動が選ぶモード。歩きながらの組み直しは描画と内蔵サーバーに1コアずつ残した半分のスレッドで回すので、4スレッド以下では
     * 1本になり、質重視の8ブロックごとでは組み直しが歩く速さに追いつかない。2スレッド以下は描画の分も取り合うので軽量。
     * 起動中にスレッド数は変わらないので、起動時に1度決める。
     */
    private static final RoutingMode AUTO_RESOLVED = forThreads(Runtime.getRuntime().availableProcessors());

    // キーを組み立てずに書くのは、langの未使用・未定義キーを探すテストがコード中の文字列で突き合わせるため
    private final String translationKey;

    RoutingMode(String translationKey) {
        this.translationKey = translationKey;
    }

    public String translationKey() {
        return translationKey;
    }

    /** 実際に使うモード。自動ならこのPCのスレッド数で決まったもの。 */
    public RoutingMode resolved() {
        return this == AUTO ? AUTO_RESOLVED : this;
    }

    static RoutingMode forThreads(int threads) {
        if (threads <= 2) {
            return LIGHT;
        }
        return threads <= 4 ? BALANCED : QUALITY;
    }
}

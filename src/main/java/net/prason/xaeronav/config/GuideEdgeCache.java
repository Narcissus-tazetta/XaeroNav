package net.prason.xaeronav.config;

/**
 * 航法グラフのガイドを組み直すとき、セクションをまたぐ辺を覚えておくか。覚えると組み直しのCPUが約7%減り、
 * 窓224で28〜42MB余分に持つ。値（経路）はどれでも同じ。
 *
 * <p>自動の切り替えは{@code NavGraphGuide}にある。
 */
public enum GuideEdgeCache {
    /** ヒープに航法グラフの広い窓を使える余裕があるときだけ覚える。 */
    AUTO("gui.xaeronav.config.guide_edge_cache.auto"),
    ON("gui.xaeronav.config.guide_edge_cache.on"),
    OFF("gui.xaeronav.config.guide_edge_cache.off");

    // キーを組み立てずに書くのは、langの未使用・未定義キーを探すテストがコード中の文字列で突き合わせるため
    private final String translationKey;

    GuideEdgeCache(String translationKey) {
        this.translationKey = translationKey;
    }

    public String translationKey() {
        return translationKey;
    }
}

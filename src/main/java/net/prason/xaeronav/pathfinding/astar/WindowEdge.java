package net.prason.xaeronav.pathfinding.astar;

/**
 * 航法グラフの窓の縁の帯。探索がここの床に立ったら、目的地に届いていなくても
 * {@link PathResult.Termination#REACHED_EDGE}で終える。
 *
 * <p>窓の中の道はガイドが知っているので、縁まで解き切れば十分で、その先は次の窓で継ぎ足す。目的地を狙ったまま
 * 予算切れの途中の点（{@code AStarPathfinder#selectFallback}）で終えると、予算に収まる手前の点を選んで
 * 登って降りる遠回りになり、縁の手前の1点（着地点）を狙うと、窓の外の推定が過小な脇の出口に縛られる。
 *
 * @param centerX 窓の中心
 * @param centerZ 窓の中心
 * @param edge    中心からのチェビシェフ距離がこれ以上、{@code radius}以下の列が縁の帯
 * @param radius  窓の半径。窓の外は値が縁の外の推定だけなので、そこで終えても窓の中を解き切ったことにならない
 *                （古い窓・先に出す小さい窓では、探索の箱が窓の外へはみ出す）
 */
public record WindowEdge(int centerX, int centerZ, int edge, int radius) {

    boolean inBand(int x, int z) {
        int fromCenter = fromCenter(x, z);
        return fromCenter >= edge && fromCenter <= radius;
    }

    /** 帯か、その外。始点がここなら縁では終えない（始点を取り出した所で0手で終わる・窓の外から後戻りする）。 */
    boolean pastEdge(int x, int z) {
        return fromCenter(x, z) >= edge;
    }

    private int fromCenter(int x, int z) {
        return Math.max(Math.abs(x - centerX), Math.abs(z - centerZ));
    }
}

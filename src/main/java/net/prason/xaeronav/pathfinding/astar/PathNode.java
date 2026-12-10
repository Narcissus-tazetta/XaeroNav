package net.prason.xaeronav.pathfinding.astar;

import net.prason.xaeronav.pathfinding.cost.ActionCosts;

/**
 * 探索中の1ノード。座標ごとに1つだけ生成し、コスト・経路・ヒープ位置をすべてここに持たせる。
 *
 * <p>gScore・cameFrom・closedを別々のMapに分けると、ノード1つあたり複数回のハッシュ計算と
 * エントリ確保が発生する。1オブジェクトに集約することで、ノードのハッシュ引きは
 * {@link AStarPathfinder}の座標→ノードのMap1本だけになる。
 */
final class PathNode {

    final int x;
    final int y;
    final int z;

    /**
     * ボートに乗った状態か。<b>座標と並ぶノードの同一性の一部</b>で、
     * {@link AStarPathfinder}は乗っている状態と乗っていない状態を別のノードとして持つ。
     *
     * <p>{@link #bridgeRun}や{@link #submergedTicks}のように非キーの近似にできない。乗る手間は
     * 1手に集中する大きな一時コストで、A*は安い辺から展開するため、同一ノードに集約すると
     * <b>必ず泳ぎ側が先に確定して{@link #closed}になり、ボートの枝が二度と改善できない</b>——
     * 総コストでどれだけ有利でも選ばれなくなる。
     */
    final boolean boating;

    /**
     * 乗り物に乗ったままか（{@link MountMoves}）。{@link #boating}と同じくノードの同一性の一部で、座標の意味も違う
     * ——乗っているノードの座標は2×2の足場の角。
     */
    final boolean mounted;

    /**
     * ゴールまでの推定コスト。生成時に1度だけ計算する。{@link #guideHole}のノードだけ、緩和のたびに親から引き継いで上がる。
     */
    double estimatedCostToGoal;

    /** ガイドがこのセルの値を持たない（{@link CostToGo#searchEstimate}が{@link Double#NaN}）。 */
    final boolean guideHole;

    double cost = ActionCosts.INFEASIBLE;
    double combinedCost;

    PathNode previous;
    MoveKind kind;

    /**
     * ここまで連続して、自分で置いた足場の上を進んだブロック数（{@link MoveKind#BRIDGE}と
     * {@link MoveKind#PILLAR}）。{@link AStarPathfinder#addBridge}が上限判定に使う。
     *
     * <p>0に戻るのは<b>地形として実在する床に立ったとき</b>。Traverse・Ascend・Descend・Fall・Jumpは
     * どれも到着先の足元が地形データ上{@code standable}であることを要求するので、これらを挟めば
     * 自然に0へ戻る。Pillarだけは足場を要求しない（自分が直前に置いたブロックの上に立つため）ので、
     * 数え直さずに引き継ぐ——ここで0に戻していた頃は、橋を上限まで架けてから1マス積むだけで
     * 上限を破れた。
     *
     * <p><b>このノードの同一性には含まれない</b>（キーは座標のみ）。同じセルへ短い橋で来た経路と
     * 長い橋で来た経路は同じノードに集約され、先に最安で確定した方の連続長が残る。辺コスト自体は
     * 連続長に依存しない（上限を超えた橋を作らないだけ）ので経路のコストは歪まないが、
     * 上限の判定は「最安で到達した経路の連続長」に基づく近似になる——飛び石を挟めば安く渡れる
     * 地形で、その飛び石経由の可能性を取りこぼしうる。取りこぼした結果「範囲内に道が無い」に
     * なった場合は{@link AStarPathfinder#bridgeRunCapBlocked()}を見て上限を外して探し直す。
     */
    int bridgeRun;

    /**
     * ここまでの経路で置いた足場の総数（{@link MoveKind#BRIDGE}と{@link MoveKind#PILLAR}）。
     * {@link AStarPathfinder#addBridge}が持ち物の予算との比較に使う。始点は0とは限らない——
     * 手前の区間が使うと決まっている枚数を{@link Carryover#placedBlocks()}で受け取る。
     *
     * <p><b>{@link #bridgeRun}と違い、床に立っても0に戻らない。</b>あちらは「1本の橋が何マス
     * 続いているか」で外したときの危険を測るのに対し、こちらは消費した資源の累積——渡り切って
     * 地面に降りてもブロックは戻ってこない。
     *
     * <p>{@link #bridgeRun}と同じく<b>このノードの同一性には含まれない</b>（キーは座標のみ）。
     * 同じセルへ設置の少ない経路と多い経路で来た場合、先に最安で確定した方の値が残る近似になる。
     * 辺コストはこの値に依存しない（予算を超えた橋を作らないだけ）ので経路のコストは歪まない。
     * 取りこぼした結果「範囲内に道が無い」になった場合は
     * {@link AStarPathfinder#placedBudgetBlocked()}を見て予算を外して探し直す。
     */
    int placedTotal;

    /**
     * ここまで頭が水に浸かったまま経過したtick数。水面に顔を出すか陸に上がれば0に戻る。
     * {@link AStarPathfinder#relax}が上限判定に使う。
     *
     * <p>空気は{@code AIR_SUPPLY_TICKS}で尽きるので、これは「息が続くか」そのもの。
     * <b>マス数ではなくtickで数える</b>のが要点——水中の採掘は1マスに数十tick、しかも
     * 泳ぎながらなら25倍かかるのに、マス数で数えると40tickの採掘が「1マス」にしかならず、
     * 水中を掘り進む経路が息の上限をすり抜けていた。
     *
     * <p>数える基準が<b>頭のセル</b>なのはバニラに合わせたため——{@code LivingEntity#baseTick}は
     * {@code isEyeInFluid(WATER)}で空気を減らすので、腰まで浸かっていても顔が出ていれば減らない。
     *
     * <p>{@link #bridgeRun}と同じく<b>ノードの同一性には含まれない</b>（キーは座標のみ）。
     * 同じセルへ短い潜水で来た経路と長い潜水で来た経路は同じノードに集約され、先に最安で
     * 確定した方が残る。上限のせいで範囲内に道が無くなった場合は
     * {@link AStarPathfinder#submergedRunCapBlocked()}を見て上限を外して探し直す。
     *
     * <p>始点は常に0から数える。潜り始めに空気が満タンとは限らないぶんは、上限側に
     * 余裕を持たせて吸収している。
     */
    double submergedTicks;

    /**
     * ここより前の経路で地形を変えた（掘った・置いた）手のうち、最も近い節点。無ければnull。展開したときに書く。
     * {@link PathEdits}が{@link #previous}を全部辿らず、変えた手だけを1回の参照ずつ飛び石で辿るのに使う
     * （{@code previous}を経由すると1手に2回の参照になり、展開ごとに辿るぶんがそのまま倍になる）。
     *
     * <p>{@link #bridgeRun}と同じく<b>このノードの同一性には含まれない</b>。
     */
    PathNode priorEdit;

    /**
     * この手が掘ったセル。到着した列の{@code y}からの高さを下位32ビット、{@link MoveKind#ASCEND}の踏み切り地点の列の
     * {@code previous.y + 2}からの高さを上位32ビットに持つ（掘るセルはこの2列にしか無い——{@code collectDigCells}）。
     * {@link PathEdits}が祖先を辿るたびに掘ったセルを計算し直すと、それだけで探索1回に千万回を超えた。
     * 展開したときに書く（それまでは0）。
     */
    long digMask;

    /** 地形を変えた手だけに書く、飛ばし読みの梯子（{@code PathEdits#link}）。経路の始点から数えた変えた手の番号。 */
    int editDepth;
    /** 梯子でまとめた手を飛ばした先の、地形を変えた節点。 */
    PathNode editSkip;
    /** 梯子でまとめた手が変えた列の範囲。x・zの最小・最大を、この節点からの16ビットの差で持つ。 */
    long editSpan;

    /** {@link BinaryHeapOpenSet}内での位置。decrease-keyに必要。-1はオープンセット外を表す。 */
    int heapPosition = -1;

    /**
     * 一度展開したか。{@link #heapPosition}では「今オープンセットに入っているか」しか分からず、
     * 展開済みのノードは未発見のノードと見分けがつかない。
     *
     * <p>ヒューリスティックに重みを掛けると一貫性が崩れ、展開済みのノードのコストが後から改善しうる。
     * そのたびにオープンセットへ戻すと同じセルを何度も展開し直す（実測で1セルあたり6回超、
     * 到達に必要な展開数が異なるセル数の6倍に膨らんでいた）。戻さない代わりに、経路のコストは
     * 最適の{@code heuristicWeight}倍以内に収まる（重み付きA*の保証）。
     */
    boolean closed;

    /**
     * 横に踏み外したら死ぬ場所があるか（{@code AStarPathfinder#edgeHazardPenalty}の覚え書き）。0は未判定・1は無し・2は有り。
     * 1セルへは周りの多くの手から着くので、手ごとに周りを読み直すとネザーのランダム経路検査が約1割遅かった。
     */
    byte edgeHazard;

    /**
     * ここまでのうちトロッコで走った手の値段の和。終点選びの賭けの上限（{@code AStarPathfinder#FALLBACK_BUDGET_TICKS}）からは
     * 除く——上限はガイドの見積もりを当てにして遠くへ賭けすぎないためのもので、乗車は線路を模擬した確かな手だから。
     */
    double rideCost;

    PathNode(int x, int y, int z, boolean boating, double estimatedCostToGoal) {
        this(x, y, z, boating, false, estimatedCostToGoal, false);
    }

    PathNode(int x, int y, int z, boolean boating, boolean mounted, double estimatedCostToGoal, boolean guideHole) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.boating = boating;
        this.mounted = mounted;
        this.estimatedCostToGoal = estimatedCostToGoal;
        this.guideHole = guideHole;
    }

    boolean isOpen() {
        return heapPosition != -1;
    }
}

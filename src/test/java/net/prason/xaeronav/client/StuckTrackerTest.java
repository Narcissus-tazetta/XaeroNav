package net.prason.xaeronav.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.astar.PathResult;
import net.prason.xaeronav.pathfinding.astar.PathResult.Termination;
import net.prason.xaeronav.pathfinding.astar.MovementType;
import net.prason.xaeronav.pathfinding.astar.PathRisk;
import net.prason.xaeronav.pathfinding.astar.PathStep;

/**
 * {@link StuckTracker}の単体テスト。
 *
 * <p>{@code noteOutcome}の最初の呼び出しは必ず「前進した」扱いになる（比較対象となる
 * 最接近距離がまだ無いため）。詰みの連続をテストするときは、まず1回ベースラインを
 * 作ってから、同じ地点・進んでいない結果を繰り返す。
 */
class StuckTrackerTest {

    private static final BlockPos GOAL = new BlockPos(1000, 64, 0);
    private static final BlockPos START = new BlockPos(0, 64, 0);
    private static final BlockPos FAR_START = new BlockPos(0, 64, 500);

    private static PathResult incomplete(Termination termination) {
        return new PathResult(List.of(), termination, 0, 0);
    }

    @Test
    void firstOutcomeNeverCountsAsStalled() {
        StuckTracker tracker = new StuckTracker();
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false,
                new NetherVoxelGuide()::noteStalled);

        assertFalse(tracker.stranded(), "比較対象がまだ無い最初の探索は前進扱いになる");
        assertNull(tracker.reason());
    }

    @Test
    void repeatedNonProgressFromTheSameSpotEventuallyGetsStuck() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        // 1回目でベースライン(1000ブロック)を作る
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);

        // 同じ地点・同じ距離のまま3回はまだ詰みと判断しない（SEARCH_STREAK=4回目で確定）
        for (int i = 0; i < 3; i++) {
            tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
            assertNull(tracker.reason(), "streak " + i + "回目ではまだ確定しない");
            assertTrue(tracker.stranded());
        }

        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        assertEquals(PathfindingState.StuckReason.NO_WAY_THROUGH, tracker.reason());
        assertEquals(PathfindingState.StuckReason.NO_WAY_THROUGH, tracker.takePendingNotice(),
                "詰みが確定した回はチャット通知も一緒に立つ");
        assertNull(tracker.takePendingNotice(), "通知は1度取り出したら消える（2回出さない）");
    }

    @Test
    void confirmsUntilTheVerdict() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        int searches = 0;
        while (tracker.confirming()) {
            tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
            searches++;
            assertTrue(searches <= 5, "同じ場所からの失敗を重ねれば必ず決まる");
        }
        assertEquals(PathfindingState.StuckReason.NO_WAY_THROUGH, tracker.reason());
    }

    @Test
    void doesNotConfirmNextToTheGoalWhereNoVerdictIsEverReached() {
        StuckTracker tracker = new StuckTracker();
        BlockPos beside = new BlockPos(999, 64, 0);
        tracker.noteOutcome(beside, beside, GOAL, false, incomplete(Termination.EXHAUSTED), false,
                new NetherVoxelGuide()::noteStalled);

        assertFalse(tracker.confirming());
    }

    @Test
    void routeUnmappedTakesPriorityOverTerminationReason() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET), true, voxelGuide::noteStalled);
        for (int i = 0; i < 4; i++) {
            tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET), true, voxelGuide::noteStalled);
        }
        assertEquals(PathfindingState.StuckReason.UNMAPPED, tracker.reason(),
                "層1が目的地まで届いていないなら、打ち切り理由に関わらずUNMAPPEDを優先する");
    }

    @Test
    void resourceExhaustionWithoutUnmappedRouteIsSearchTooHard() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET), false, voxelGuide::noteStalled);
        for (int i = 0; i < 4; i++) {
            tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET), false, voxelGuide::noteStalled);
        }
        assertEquals(PathfindingState.StuckReason.SEARCH_TOO_HARD, tracker.reason());
    }

    @Test
    void exhaustingWithinStrictLimitsSaysTheLimitsAreInTheWay() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        PathResult held = incomplete(Termination.EXHAUSTED).withLimitsHeld();
        for (int i = 0; i < 5; i++) {
            tracker.noteOutcome(START, START, GOAL, false, held, false, voxelGuide::noteStalled);
        }
        assertEquals(PathfindingState.StuckReason.LIMITS_HELD, tracker.reason(),
                "上限が捨てた手を試していないのに「道が無い」と言わない");
    }

    @Test
    void limitsFoundOnceInTheStreakAreTheReason() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET).withLimitsHeld(), false,
                voxelGuide::noteStalled);
        for (int i = 0; i < 3; i++) {
            tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET), false,
                    voxelGuide::noteStalled);
        }
        assertEquals(PathfindingState.StuckReason.LIMITS_HELD, tracker.reason(),
                "理由まで突き止められた回があるのに「複雑すぎる」と言った");
    }

    /** 行き止まりの島の上を歩き回っても、前へ進めていないなら塞いでいるのは同じ上限。 */
    @Test
    void limitsStayTheReasonWhileWalkingAroundWithoutProgress() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET).withLimitsHeld(), false,
                voxelGuide::noteStalled);
        for (int i = 0; i < 4; i++) {
            tracker.noteOutcome(FAR_START, FAR_START, GOAL, false, incomplete(Termination.NODE_BUDGET), false,
                    voxelGuide::noteStalled);
        }
        assertEquals(PathfindingState.StuckReason.LIMITS_HELD, tracker.reason());
    }

    /** 継ぎ足しの失敗は詰みに数えないが、そこで分かった理由は残る。 */
    @Test
    void limitsFoundWhileExtendingAreTheReasonButDoNotCountAsAFailure() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET), false, voxelGuide::noteStalled);
        for (int i = 0; i < 5; i++) {
            tracker.noteLimitsHeld(START);
        }
        assertFalse(tracker.stranded());
        for (int i = 0; i < 4; i++) {
            tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET), false,
                    voxelGuide::noteStalled);
        }
        assertEquals(PathfindingState.StuckReason.LIMITS_HELD, tracker.reason());
    }

    @Test
    void provenLimitsAreReportedSooner() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        PathResult held = incomplete(Termination.EXHAUSTED).withLimitsHeld();
        tracker.noteOutcome(START, START, GOAL, false, held, false, voxelGuide::noteStalled);
        tracker.noteGoalSearch(START, held);
        tracker.noteOutcome(START, START, GOAL, false, held, false, voxelGuide::noteStalled);
        assertNull(tracker.reason(), "1回の失敗では言い切らない");
        tracker.noteOutcome(START, START, GOAL, false, held, false, voxelGuide::noteStalled);
        assertEquals(PathfindingState.StuckReason.LIMITS_HELD, tracker.reason());
    }

    /** 途中の着地点が塞がれていても、歩いた先で選ぶ別の着地点へは行けることがある（実機のエンドで、歩き始めに誤って尋ねた）。 */
    @Test
    void limitsProvenOnlyForAStopOnTheWayAreNotReportedSooner() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET), false, voxelGuide::noteStalled);
        PathResult held = incomplete(Termination.EXHAUSTED).withLimitsHeld();
        tracker.noteLimits(held);
        tracker.noteOutcome(START, START, GOAL, false, held, false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET).withLimitsHeld(), false,
                voxelGuide::noteStalled);
        assertNull(tracker.reason());
    }

    /**
     * 目的地へは行けないと証明した探索が、再挑戦の途中で失敗に数えられていなくても、同じ場所の次の失敗で伝える。離れた場所の
     * 証明と、経由地が塞がれていただけの証明では早めない。
     */
    @Test
    void aFailedRetryWhereTheGoalWasProvenBlockedIsEnough() {
        PathResult held = incomplete(Termination.EXHAUSTED).withLimitsHeld();
        PathResult retried = incomplete(Termination.NODE_BUDGET);
        BlockPos elsewhere = START.offset(0, 0, 20);

        StuckTracker sameSpot = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        sameSpot.noteOutcome(START, START, GOAL, false, retried, false, voxelGuide::noteStalled);
        sameSpot.noteLimits(held);
        sameSpot.noteGoalSearch(START, held);
        assertNull(sameSpot.reason());
        sameSpot.noteOutcome(START, START, GOAL, false, retried, false, voxelGuide::noteStalled);
        assertEquals(PathfindingState.StuckReason.LIMITS_HELD, sameSpot.reason());

        StuckTracker movedAway = new StuckTracker();
        movedAway.noteOutcome(START, START, GOAL, false, retried, false, voxelGuide::noteStalled);
        movedAway.noteLimits(held);
        movedAway.noteGoalSearch(START, held);
        movedAway.noteOutcome(elsewhere, elsewhere, GOAL, false, retried, false, voxelGuide::noteStalled);
        assertNull(movedAway.reason());

        StuckTracker waypointOnly = new StuckTracker();
        waypointOnly.noteOutcome(START, START, GOAL, false, retried, false, voxelGuide::noteStalled);
        waypointOnly.noteLimits(held);
        waypointOnly.noteOutcome(START, START, GOAL, false, retried, false, voxelGuide::noteStalled);
        assertNull(waypointOnly.reason());
    }

    /** 予算切れで挙がった理由は確定ではない（実機のエンドで、歩き始めに誤って知らせ、そのあと進めた）。 */
    @Test
    void limitsFoundByAnUnfinishedSearchAreNotReportedSooner() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        PathResult held = incomplete(Termination.NODE_BUDGET).withLimitsHeld();
        for (int i = 0; i < 4; i++) {
            tracker.noteOutcome(START, START, GOAL, false, held, false, voxelGuide::noteStalled);
        }
        assertNull(tracker.reason());
        tracker.noteOutcome(START, START, GOAL, false, held, false, voxelGuide::noteStalled);
        assertEquals(PathfindingState.StuckReason.LIMITS_HELD, tracker.reason());
    }

    /** 上限で止まった場所を越えたあとの行き止まりまで、上限のせいにしない。 */
    @Test
    void progressForgetsThatTheLimitsWereInTheWay() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        BlockPos closer = new BlockPos(500, 64, 0);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.NODE_BUDGET).withLimitsHeld(), false,
                voxelGuide::noteStalled);
        for (int i = 0; i < 5; i++) {
            tracker.noteOutcome(closer, closer, GOAL, false, incomplete(Termination.NODE_BUDGET), false,
                    voxelGuide::noteStalled);
        }
        assertEquals(PathfindingState.StuckReason.SEARCH_TOO_HARD, tracker.reason());
    }

    @Test
    void movingFarBetweenAttemptsResetsTheStreak() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        assertTrue(tracker.stranded());

        // 遠く離れた地点からの失敗は「別の実験」なので連続に数えない
        tracker.noteOutcome(FAR_START, FAR_START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(FAR_START, FAR_START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(FAR_START, FAR_START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        assertNull(tracker.reason(), "同じ地点で4連続にならない限り確定しない");
    }

    @Test
    void meaningfulProgressResetsTheStreak() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        assertTrue(tracker.stranded());

        // 目的地に10ブロック（PROGRESS_BLOCKS=8を超える）近づいた地点からの探索は前進とみなす
        BlockPos closer = new BlockPos(10, 64, 0);
        tracker.noteOutcome(closer, closer, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        assertFalse(tracker.stranded(), "意味のある前進で連続カウントが戻る");
    }

    @Test
    void completeGroundRouteOverridesStuckState() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        assertEquals(PathfindingState.StuckReason.NO_WAY_THROUGH, tracker.reason());

        // 完走した地上経路が出ている間は、詰みの探索がその先で何回失敗しても詰みではない
        tracker.noteOutcome(START, START, GOAL, true, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        assertNull(tracker.reason());
        assertFalse(tracker.stranded());
    }

    @Test
    void resetClearsEverythingIncludingReason() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        assertEquals(PathfindingState.StuckReason.NO_WAY_THROUGH, tracker.reason());

        tracker.reset();
        assertNull(tracker.reason());
        assertFalse(tracker.stranded());
        assertNull(tracker.takePendingNotice());

        // resetの後は最接近距離もリセットされているので、遠い目的地からでもまたベースラインを作り直す
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        assertFalse(tracker.stranded(), "reset後の最初の探索はまた前進扱いになる");
    }

    @Test
    void clearReasonOnlyClearsTheVerdictNotTheStreak() {
        StuckTracker tracker = new StuckTracker();
        NetherVoxelGuide voxelGuide = new NetherVoxelGuide();
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        tracker.noteOutcome(START, START, GOAL, false, incomplete(Termination.EXHAUSTED), false, voxelGuide::noteStalled);
        assertTrue(tracker.stranded());

        // 到着時はclearReason()だけを呼ぶ（reason判定は無いのでこの時点で影響は無いが、
        // 到着後にすぐ同じ座標へ再度向かう場合を想定した継続性の確認）
        tracker.clearReason();
        assertNull(tracker.reason());
        assertTrue(tracker.stranded(), "clearReasonは連続カウントまでは戻さない（PathfindingState#arrive参照）");
    }

    @Test
    void retryDueRequiresEitherMovementOrElapsedInterval() {
        StuckTracker tracker = new StuckTracker();
        BlockPos lastStart = new BlockPos(0, 64, 0);

        assertTrue(tracker.retryDue(null, lastStart, false), "始点が無ければいつでも再挑戦してよい");
        assertTrue(tracker.retryDue(lastStart, new BlockPos(20, 64, 0), false), "16ブロック以上動けば再挑戦してよい");
        assertFalse(tracker.retryDue(lastStart, new BlockPos(5, 64, 0), false),
                "動いておらず間隔もまだなら再挑戦しない");
        assertTrue(tracker.retryDue(lastStart, new BlockPos(5, 64, 0), true), "間隔が経てば動いていなくても再挑戦する");
    }

    private static PathStep walk(BlockPos pos) {
        return new PathStep(pos, MovementType.TRAVERSE, 4.0, List.of(), List.of(), PathRisk.NONE, null);
    }

    private static PathResult partialTo(BlockPos end) {
        return new PathResult(List.of(walk(end)), Termination.NODE_BUDGET, 0, 0);
    }

    @Test
    void partialPathsThatGetNoCloserAreWithheldOnceTheLimitsAreKnownToHold() {
        StuckTracker tracker = new StuckTracker();
        BlockPos edge = new BlockPos(300, 64, 0);
        BlockPos inland = new BlockPos(250, 64, 0);
        tracker.noteOutcome(START, edge, GOAL, false, partialTo(edge), false, () -> { });
        assertFalse(tracker.wandersUnderLimits(edge, inland, GOAL, partialTo(inland)), "上限が理由と分かるまでは出す");

        tracker.noteLimitsHeld(START);
        assertTrue(tracker.wandersUnderLimits(edge, inland, GOAL, partialTo(inland)));
        BlockPos sideways = new BlockPos(298, 64, 40);
        assertTrue(tracker.wandersUnderLimits(edge, sideways, GOAL, partialTo(sideways)), "縁から横へ逸れるだけの線も出さない");
        assertFalse(tracker.wandersUnderLimits(inland, edge, GOAL, partialTo(edge)), "塞がれた縁まで戻る線は出す");
        assertFalse(tracker.wandersUnderLimits(START, inland, GOAL, partialTo(inland)), "離れた人を連れ戻す線は出す");
        assertFalse(tracker.wandersUnderLimits(edge, inland, GOAL,
                new PathResult(List.of(walk(inland)), Termination.REACHED_EDGE, 0, 0)));

        BlockPos closer = new BlockPos(400, 64, 0);
        tracker.noteOutcome(edge, closer, GOAL, false, partialTo(closer), false, () -> { });
        assertFalse(tracker.wandersUnderLimits(closer, edge, GOAL, partialTo(edge)), "前進したら忘れる");
    }

    @Test
    void asksAtOnceAtAnEdgeTheExtensionsAlreadyFoundBlocked() {
        BlockPos edge = new BlockPos(300, 64, 0);
        PathResult held = incomplete(Termination.NODE_BUDGET).withLimitsHeld();

        StuckTracker tracker = new StuckTracker();
        tracker.noteOutcome(START, edge, GOAL, false, partialTo(edge), false, () -> { });
        tracker.noteLimitsHeld(edge);
        tracker.noteOutcome(START, START, GOAL, false, held, false, () -> { });
        assertNull(tracker.reason(), "縁に着く前は、歩いて読み込みが進むのを待つ");
        tracker.noteOutcome(edge, edge, GOAL, false, held, false, () -> { });
        assertEquals(PathfindingState.StuckReason.LIMITS_HELD, tracker.reason());

        // 縁までの線が完走した状態で出ていて、その間に継ぎ足しが塞がれた場合。歩き終えた直後の失敗を前進と取り違えない
        StuckTracker walked = new StuckTracker();
        walked.noteOutcome(START, START, GOAL, false, partialTo(START), false, () -> { });
        walked.noteOutcome(START, edge, GOAL, true, partialTo(edge), false, () -> { });
        walked.noteLimitsHeld(edge);
        walked.noteOutcome(edge, edge, GOAL, false, held, false, () -> { });
        assertEquals(PathfindingState.StuckReason.LIMITS_HELD, walked.reason());

        StuckTracker unprobed = new StuckTracker();
        unprobed.noteOutcome(START, edge, GOAL, false, partialTo(edge), false, () -> { });
        unprobed.noteOutcome(edge, edge, GOAL, false, held, false, () -> { });
        assertNull(unprobed.reason(), "縁からの継ぎ足しで確かめていなければ、1回では決めない");
    }
}

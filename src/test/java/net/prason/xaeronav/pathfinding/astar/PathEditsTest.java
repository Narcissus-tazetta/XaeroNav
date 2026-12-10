package net.prason.xaeronav.pathfinding.astar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.prason.xaeronav.pathfinding.world.FakeCells;
import net.prason.xaeronav.pathfinding.world.PlannedCellSource;
import net.prason.xaeronav.pathfinding.world.SearchBounds;

class PathEditsTest {

    @Test
    void readsTheLatestEditAtEachHeightEvenAfterWidening() {
        FakeCells cells = FakeCells.empty(new SearchBounds(-1, -64, 0, 4, 66, 1))
                .set(0, -64, 0, FakeCells.BEDROCK)
                .set(0, -1, 0, FakeCells.BEDROCK)
                .set(0, 0, 0, FakeCells.STONE)
                .set(0, 64, 0, FakeCells.STONE)
                .set(4, 1, 1, FakeCells.STONE);
        PathEdits edits = new PathEdits(new AStarPathfinder(cells));
        PathNode start = new PathNode(-1, 64, 0, false, 0.0);
        PathNode upperDig = step(edits, start, 0, 64, 0, MoveKind.TRAVERSE);
        PathNode drop = step(edits, upperDig, 1, 0, 0, MoveKind.FALL_MLG);
        PathNode lowerDig = step(edits, drop, 0, 0, 0, MoveKind.TRAVERSE);
        assertEquals(-1, edits.firstNonAirBelow(lowerDig, 0, 64, 0));

        PathNode current = step(edits, lowerDig, 0, 1, 0, MoveKind.PILLAR);
        for (int x = 1; x <= 4; x++) {
            current = step(edits, current, x, 1, 0, MoveKind.TRAVERSE);
        }
        assertTrue(edits.columnEdited(current, 0, 0));
        assertEquals(PlannedCellSource.PLACED, edits.cell(current, 0, 0, 0));
        assertEquals(PlannedCellSource.REMOVED, edits.cell(current, 0, 64, 0));
        assertEquals(cells.cell(0, -64, 0), edits.cell(current, 0, -64, 0));
        assertEquals(0, edits.firstNonAirBelow(current, 0, 64, 0));

        PathNode otherStart = new PathNode(3, 1, 1, false, 0.0);
        PathNode other = step(edits, otherStart, 4, 1, 1, MoveKind.TRAVERSE);
        assertFalse(edits.columnEdited(other, 0, 0));
        assertEquals(cells.cell(0, 64, 0), edits.cell(other, 0, 64, 0));
    }

    private static PathNode step(PathEdits edits, PathNode from, int x, int y, int z, MoveKind kind) {
        PathNode to = new PathNode(x, y, z, false, 0.0);
        to.previous = from;
        to.kind = kind;
        edits.prepare(to);
        return to;
    }
}

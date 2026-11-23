package vpmcp.write;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.vp.plugin.diagram.IConnectorUIModel;
import java.awt.Point;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Issue #1 (captions of fresh actions and lanes) and issue #3 (connect paths). */
class FreshViewFixesTest {

    private static void assertInside(int[] box, int x, int y, int width, int height) {
        assertNotNull(box);
        assertTrue(box[2] > 0 && box[3] > 0, "caption box must have an area");
        assertTrue(box[0] >= x && box[1] >= y, "caption starts inside the shape");
        assertTrue(box[0] + box[2] <= x + width && box[1] + box[3] <= y + height, "caption ends inside the shape");
    }

    @Test
    void emptyActionCaptionGetsABoxInsideTheShape() {
        assertInside(BatchApplier.freshCaptionBounds("ActivityAction", 100, 100, 120, 40, 0, 0),
                100, 100, 120, 40);
    }

    @Test
    void emptyLaneCaptionSitsInTheHeaderBand() {
        int[] box = BatchApplier.freshCaptionBounds("ActivityPartition", 50, 20, 200, 400, 0, 0);

        assertInside(box, 50, 20, 200, 400);
        assertTrue(box[1] + box[3] < 20 + 400 / 4, "lane name belongs near the top edge");
    }

    @Test
    void captionVpAlreadySizedIsLeftAlone() {
        assertNull(BatchApplier.freshCaptionBounds("ActivityAction", 100, 100, 120, 40, 60, 16));
        assertNull(BatchApplier.freshCaptionBounds("ActivityPartition", 0, 0, 200, 400, 80, 18));
    }

    @Test
    void otherTypesKeepVpCaptionEvenWhenEmpty() {
        // An initial node's name is normally hidden; drawing one would be wrong.
        assertNull(BatchApplier.freshCaptionBounds("InitialNode", 0, 0, 20, 20, 0, 0));
        assertNull(BatchApplier.freshCaptionBounds("UseCase", 0, 0, 120, 60, 0, 0));
    }

    @Test
    void actorsStatesAndDecisionsKeepTheirEarlierFix() {
        assertArrayEquals(BatchApplier.actorCaptionBounds(10, 10, 30, 60),
                BatchApplier.freshCaptionBounds("Actor", 10, 10, 30, 60, 50, 15));
        assertArrayEquals(BatchApplier.insideCaptionBounds(10, 10, 120, 60),
                BatchApplier.freshCaptionBounds("State2", 10, 10, 120, 60, 0, 0));
        assertArrayEquals(BatchApplier.insideCaptionBounds(10, 10, 40, 40),
                BatchApplier.freshCaptionBounds("DecisionNode", 10, 10, 40, 40, 0, 0));
    }

    @Test
    void tinyShapeStillGetsAPositiveCaption() {
        int[] box = BatchApplier.freshCaptionBounds("ActivityAction", 0, 0, 4, 4, 0, 0);

        assertTrue(box[2] > 0 && box[3] > 0);
    }

    @Test
    void samePathComparesEveryPointInOrder() {
        Point[] path = {new Point(1, 1), new Point(5, 1), new Point(5, 9)};

        assertTrue(BatchApplier.samePath(path, path.clone()));
        assertFalse(BatchApplier.samePath(path, new Point[] {path[0], path[2]}));
        assertFalse(BatchApplier.samePath(path, new Point[] {path[0], path[2], path[1]}));
        assertFalse(BatchApplier.samePath(null, path));
        assertTrue(BatchApplier.samePath(null, new Point[0]));
    }

    /** A connector that, like VP's createConnector, kept only the two end points. */
    private static IConnectorUIModel connectorWith(List<Point> points, int[] writes) {
        return (IConnectorUIModel) Proxy.newProxyInstance(getLoader(), new Class<?>[] {IConnectorUIModel.class},
                (self, method, args) -> {
                    switch (method.getName()) {
                        case "getPoints": return points.toArray(new Point[0]);
                        case "clearPoints": writes[0]++; points.clear(); return null;
                        case "addPoint": writes[0]++; points.add((Point) args[0]); return null;
                        case "hashCode": return System.identityHashCode(self);
                        case "equals": return self == args[0];
                        default: throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    private static ClassLoader getLoader() {
        return FreshViewFixesTest.class.getClassLoader();
    }

    /** A model that records every name set on it; vetoes names in {@code refused}. */
    private static com.vp.plugin.model.IModelElement namedModel(String start, List<String> sets,
            java.util.Set<String> refused) {
        String[] current = {start};
        return (com.vp.plugin.model.IModelElement) Proxy.newProxyInstance(getLoader(),
                new Class<?>[] {com.vp.plugin.model.IModelElement.class}, (self, method, args) -> {
                    switch (method.getName()) {
                        case "getName": return current[0];
                        case "setName":
                            sets.add((String) args[0]);
                            if (!refused.contains(args[0])) {
                                current[0] = (String) args[0];
                            }
                            return null;
                        case "hashCode": return System.identityHashCode(self);
                        case "equals": return self == args[0];
                        default: throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    @Test
    void nameChangesAwayAndBackSoVpDrawsIt() {
        List<String> sets = new ArrayList<>();
        com.vp.plugin.model.IModelElement model = namedModel("Do Thing", sets, java.util.Set.of());

        BatchApplier.redrawName(model, "Do Thing");

        assertEquals("Do Thing", model.getName());
        assertTrue(sets.size() >= 2, "a same-name set does not redraw; the name must change");
        assertTrue(sets.stream().anyMatch(n -> !n.equals("Do Thing")));
        assertEquals("Do Thing", sets.get(sets.size() - 1));
    }

    @Test
    void nameVpDidNotKeepIsLeftForTheWarning() {
        List<String> sets = new ArrayList<>();
        com.vp.plugin.model.IModelElement model = namedModel("Class4", sets, java.util.Set.of());

        BatchApplier.redrawName(model, "Order");

        assertEquals("Class4", model.getName());
        assertTrue(sets.isEmpty());
    }

    @Test
    void refusedPlaceholderStillEndsOnTheWantedName() {
        List<String> sets = new ArrayList<>();
        com.vp.plugin.model.IModelElement model = namedModel("Lane A", sets, java.util.Set.of("Lane A ~"));

        BatchApplier.redrawName(model, "Lane A");

        assertEquals("Lane A", model.getName());
    }

    private static com.vp.plugin.diagram.IDiagramElement viewWithCaption(boolean[] visible) {
        com.vp.plugin.diagram.ICaptionUIModel caption = (com.vp.plugin.diagram.ICaptionUIModel)
                Proxy.newProxyInstance(getLoader(), new Class<?>[] {com.vp.plugin.diagram.ICaptionUIModel.class},
                        (self, method, args) -> {
                            switch (method.getName()) {
                                case "isVisible": return visible[0];
                                case "setVisible": visible[0] = (Boolean) args[0]; return null;
                                default: throw new UnsupportedOperationException(method.getName());
                            }
                        });
        return (com.vp.plugin.diagram.IDiagramElement) Proxy.newProxyInstance(getLoader(),
                new Class<?>[] {com.vp.plugin.diagram.IDiagramElement.class}, (self, method, args) -> {
                    if ("getCaptionUIModel".equals(method.getName())) {
                        return caption;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    @Test
    void defaultNameVpFilledInIsHidden() {
        boolean[] visible = {true};
        String note = BatchApplier.hideDefaultName(viewWithCaption(visible),
                namedModel("MergeNode1", new ArrayList<>(), java.util.Set.of()));

        assertFalse(visible[0]);
        assertTrue(note.contains("MergeNode1"));
    }

    @Test
    void unnamedNodeVpLeftBlankIsNotTouched() {
        boolean[] visible = {true};

        assertNull(BatchApplier.hideDefaultName(viewWithCaption(visible),
                namedModel("", new ArrayList<>(), java.util.Set.of())));
        assertTrue(visible[0]);
    }

    @Test
    void bentPathDroppedByVpIsPutBack() {
        Point[] wanted = {new Point(110, 130), new Point(180, 130), new Point(180, 300), new Point(250, 300)};
        List<Point> live = new ArrayList<>(List.of(wanted[0], wanted[3]));
        int[] writes = {0};

        assertTrue(BatchApplier.enforcePath(connectorWith(live, writes), wanted));
        assertEquals(List.of(wanted), live);
    }

    @Test
    void pathVpKeptIsNotRewritten() {
        Point[] wanted = {new Point(0, 0), new Point(10, 0), new Point(10, 10)};
        int[] writes = {0};

        assertFalse(BatchApplier.enforcePath(connectorWith(new ArrayList<>(List.of(wanted)), writes), wanted));
        assertEquals(0, writes[0]);
    }

    @Test
    void noRequestedPathLeavesVpRouting() {
        int[] writes = {0};
        IConnectorUIModel connector = connectorWith(new ArrayList<>(List.of(new Point(0, 0), new Point(9, 9))), writes);

        assertFalse(BatchApplier.enforcePath(connector, null));
        assertFalse(BatchApplier.enforcePath(connector, new Point[] {new Point(3, 3)}));
        assertEquals(0, writes[0]);
    }
}

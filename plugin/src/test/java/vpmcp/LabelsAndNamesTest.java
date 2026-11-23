package vpmcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vp.plugin.model.IProject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import vpmcp.layout.StyleProfile;
import vpmcp.layout.TextMeasure;
import vpmcp.lint.DiagramLinter;
import vpmcp.write.BatchApplier;
import vpmcp.write.PlanValidator;

/** Issues #2 (unnamed control nodes), #4 (label position/visibility), #11 (label_not_drawn). */
class LabelsAndNamesTest {

    private static final String ZWSP = "​";

    private final IProject project = VpFakes.of(IProject.class, new HashMap<>());

    private JsonObject validate(String ops) {
        return PlanValidator.validate(project, JsonParser.parseString(ops).getAsJsonArray());
    }

    private static String diagramThen(String element) {
        return "[{\"id\":\"d\",\"op\":\"create_diagram\",\"diagram_type\":\"ActivityDiagram\",\"name\":\"A\"},"
                + element + "]";
    }

    private static String node(String type, String nameField) {
        return "{\"id\":\"n\",\"op\":\"create_element\",\"diagram\":{\"ref\":\"d\"},\"model_type\":\"" + type
                + "\"" + nameField + ",\"x\":10,\"y\":10,\"width\":20,\"height\":20}";
    }

    private static boolean valid(JsonObject result) {
        return result.get("valid").getAsBoolean();
    }

    // ---- #2 ----------------------------------------------------------------

    @Test
    void controlNodesMayBeUnnamed() {
        assertTrue(valid(validate(diagramThen(node("InitialNode", "")))));
        assertTrue(valid(validate(diagramThen(node("DecisionNode", ",\"name\":\"\"")))));
    }

    @Test
    void otherTypesStillNeedAName() {
        JsonObject result = validate(diagramThen(node("Activity", "")));

        assertFalse(valid(result));
        assertTrue(result.toString().contains("InitialNode"), "the refusal lists the types that may be unnamed");
    }

    @Test
    void invisibleNamesAreRefusedWithAPointerToOmittingThem() {
        JsonObject control = validate(diagramThen(node("DecisionNode", ",\"name\":\"" + ZWSP + "\"")));
        JsonObject other = validate(diagramThen(node("Activity", ",\"name\":\"" + ZWSP + ZWSP + "\"")));

        assertFalse(valid(control));
        assertTrue(control.toString().contains("Leave"));
        assertFalse(valid(other));
    }

    @Test
    void blankNameDetection() {
        assertTrue(PlanValidator.isBlankName(ZWSP));
        assertTrue(PlanValidator.isBlankName("  ﻿⁠ "));
        assertTrue(PlanValidator.isBlankName(null));
        assertFalse(PlanValidator.isBlankName("a" + ZWSP));
        assertFalse(PlanValidator.isBlankName("Merge 1"));
    }

    // ---- #4 ----------------------------------------------------------------

    private static String style(String fields) {
        return "[{\"id\":\"d\",\"op\":\"create_diagram\",\"diagram_type\":\"ActivityDiagram\",\"name\":\"A\"},"
                + node("DecisionNode", ",\"name\":\"Paid?\"")
                + ",{\"id\":\"s\",\"op\":\"style_element\",\"element\":{\"ref\":\"n\"}" + fields + "}]";
    }

    @Test
    void labelFieldsAloneAreAValidStyle() {
        assertTrue(valid(validate(style(",\"label_visible\":false"))));
        for (String side : PlanValidator.LABEL_SIDES) {
            assertTrue(valid(validate(style(",\"label_position\":\"" + side + "\""))), side);
        }
        assertTrue(valid(validate(style(",\"label_position\":{\"x\":5,\"y\":6}"))));
        assertTrue(valid(validate(style(",\"label_position\":{\"x\":5,\"y\":6,\"width\":40,\"height\":16}"))));
    }

    @Test
    void malformedLabelFieldsAreRefused() {
        assertFalse(valid(validate(style(",\"label_visible\":\"no\""))));
        assertFalse(valid(validate(style(",\"label_position\":\"top\""))));
        assertFalse(valid(validate(style(",\"label_position\":{\"x\":5}"))));
        assertFalse(valid(validate(style(",\"label_position\":{\"x\":5,\"y\":6,\"width\":0}"))));
    }

    @Test
    void labelBoxesSitOnTheirSideWithoutCoveringTheShape() {
        int x = 100, y = 100, w = 40, h = 40, text = 60, line = 16;
        int[] above = BatchApplier.labelBoxFor("above", x, y, w, h, text, line);
        int[] below = BatchApplier.labelBoxFor("below", x, y, w, h, text, line);
        int[] left = BatchApplier.labelBoxFor("left", x, y, w, h, text, line);
        int[] right = BatchApplier.labelBoxFor("right", x, y, w, h, text, line);
        int[] inside = BatchApplier.labelBoxFor("inside", x, y, w, h, text, line);

        assertTrue(above[1] + above[3] <= y);
        assertTrue(below[1] >= y + h);
        assertTrue(left[0] + left[2] <= x);
        assertTrue(right[0] >= x + w);
        for (int[] box : new int[][] {above, below, left, right, inside}) {
            assertTrue(box[2] > text, "the box fits the text");
            assertEquals(line, box[3]);
        }
        // Centred on the shape along the other axis.
        assertEquals(x + w / 2, above[0] + above[2] / 2, 1);
        assertEquals(y + h / 2, right[1] + right[3] / 2, 1);
        assertEquals(x + w / 2, inside[0] + inside[2] / 2, 1);
    }

    // ---- lint: #11 and #2 ----------------------------------------------------

    private static JsonObject shape(String id, String type, String name, int[] caption, Boolean visible) {
        JsonObject node = new JsonObject();
        node.addProperty("id", id);
        node.addProperty("model_id", "m-" + id);
        node.addProperty("model_type", type);
        node.addProperty("name", name);
        node.addProperty("documentation", "doc");
        node.add("bounds", JsonParser.parseString("{\"x\":" + (id.hashCode() & 0xff) * 4
                + ",\"y\":400,\"width\":120,\"height\":40}"));
        node.add("child_ids", new JsonArray());
        if (caption != null) {
            JsonObject c = new JsonObject();
            if (visible != null) {
                c.addProperty("is_visible", visible);
            }
            c.add("bounds", JsonParser.parseString("{\"x\":" + caption[0] + ",\"y\":" + caption[1]
                    + ",\"width\":" + caption[2] + ",\"height\":" + caption[3] + "}"));
            JsonObject visual = new JsonObject();
            visual.add("caption", c);
            node.add("visual_properties", visual);
        }
        return node;
    }

    private static JsonObject lint(JsonObject... shapes) {
        JsonObject graph = new JsonObject();
        graph.add("diagram", JsonParser.parseString("{\"id\":\"d\",\"name\":\"T\",\"type\":\"ActivityDiagram\"}"));
        JsonArray nodes = new JsonArray();
        for (JsonObject s : shapes) {
            nodes.add(s);
        }
        graph.add("nodes", nodes);
        graph.add("edges", new JsonArray());
        return DiagramLinter.lint(graph, true, StyleProfile.defaults(), TextMeasure.fixed(6));
    }

    private static List<String> flagged(JsonObject report, String rule) {
        List<String> ids = new ArrayList<>();
        for (JsonElement item : report.getAsJsonArray("findings")) {
            JsonObject finding = item.getAsJsonObject();
            if (rule.equals(finding.get("rule").getAsString())) {
                for (JsonElement element : finding.getAsJsonArray("elements")) {
                    ids.add(element.getAsJsonObject().get("view_id").getAsString());
                }
            }
        }
        return ids;
    }

    @Test
    void zeroAreaLabelOnANamedShapeIsFlagged() {
        int[] empty = {0, 0, 0, 0};
        int[] sized = {10, 10, 80, 16};
        JsonObject report = lint(
                shape("blank", "ActivityAction", "Do Thing", empty, true),
                shape("drawn", "ActivityAction", "Do Other", sized, true),
                shape("hidden", "ActivityAction", "Quiet", empty, false),
                shape("merge", "MergeNode", "", empty, true),
                shape("nocaption", "ActivityAction", "Plain", null, null));

        assertEquals(List.of("blank"), flagged(report, "label_not_drawn"));
    }

    @Test
    void labelNotDrawnSuggestsTheOneOpFix() {
        JsonObject report = lint(shape("blank", "ActivityAction", "Do Thing", new int[] {0, 0, 0, 0}, true),
                shape("state", "State2", "Idle", new int[] {0, 0, 0, 16}, true));

        String text = report.toString();
        assertTrue(text.contains("update_element") && text.contains("m-blank"));
        assertTrue(text.contains("label_position"), "types without the redraw get a label box instead");
        assertEquals(2, flagged(report, "label_not_drawn").size());
    }

    @Test
    void unnamedMergesAreNotDuplicatesButInvisibleNamesAreFlagged() {
        JsonObject report = lint(
                shape("m1", "MergeNode", "", null, null),
                shape("m2", "MergeNode", "", null, null),
                shape("z1", "MergeNode", ZWSP, null, null),
                shape("z2", "MergeNode", ZWSP, null, null));

        assertTrue(flagged(report, "duplicate_name").isEmpty());
        assertEquals(List.of("z1", "z2"), flagged(report, "invisible_name"));
    }
}

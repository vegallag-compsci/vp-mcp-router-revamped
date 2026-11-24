package vpmcp.write;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vp.plugin.model.IModelElement;
import com.vp.plugin.model.IProject;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** move_model: re-filing model elements and diagrams in the model tree. */
class MoveModelTest {

    /** A tiny live model tree: addChild re-parents, removeChild detaches (or deletes, when asked). */
    private static final class Tree {
        final Map<String, IModelElement> byId = new LinkedHashMap<>();
        final Map<String, String> parentOf = new HashMap<>();
        boolean removeDeletes;

        IModelElement model(String id, String type, String parent) {
            IModelElement model = (IModelElement) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {IModelElement.class}, (self, method, args) -> {
                        switch (method.getName()) {
                            case "getId": return id;
                            case "getName": return id;
                            case "getModelType": return type;
                            case "getParent": return parentOf.containsKey(id) ? byId.get(parentOf.get(id)) : null;
                            case "addChild":
                                parentOf.put(((IModelElement) args[0]).getId(), id);
                                return null;
                            case "removeChild": {
                                String child = ((IModelElement) args[0]).getId();
                                parentOf.remove(child);
                                if (removeDeletes) {
                                    byId.remove(child);
                                }
                                return null;
                            }
                            case "hashCode": return System.identityHashCode(self);
                            case "equals": return self == args[0];
                            case "toString": return id;
                            default: throw new UnsupportedOperationException(method.getName());
                        }
                    });
            byId.put(id, model);
            if (parent != null) {
                parentOf.put(id, parent);
            }
            return model;
        }

        IProject project() {
            return (IProject) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {IProject.class},
                    (self, method, args) -> {
                        switch (method.getName()) {
                            case "getModelElementById": return byId.get((String) args[0]);
                            case "toAllLevelModelElementArray": return byId.values().toArray(new IModelElement[0]);
                            case "toDiagramArray": return new com.vp.plugin.diagram.IDiagramUIModel[0];
                            case "hashCode": return System.identityHashCode(self);
                            case "equals": return self == args[0];
                            default: return null;
                        }
                    });
        }
    }

    private static Tree refiling() {
        Tree tree = new Tree();
        tree.model("req", "Package", null);
        tree.model("ucs", "Package", null);
        tree.model("sys", "System", null);
        tree.model("uc1", "UseCase", "sys");
        tree.model("reqA", "Package", null);
        return tree;
    }

    private static JsonObject validate(IProject project, String ops) {
        return PlanValidator.validate(project, JsonParser.parseString(ops).getAsJsonArray());
    }

    private static boolean valid(JsonObject result) {
        return result.get("valid").getAsBoolean();
    }

    @Test
    void movesIntoExistingAndNewPackagesAreValid() {
        IProject project = refiling().project();

        JsonObject result = validate(project, "["
                + "{\"id\":\"a\",\"op\":\"move_model\",\"model\":\"reqA\",\"parent\":\"req\"},"
                + "{\"id\":\"b\",\"op\":\"move_model\",\"model\":\"sys\",\"parent\":\"ucs\"},"
                + "{\"id\":\"p\",\"op\":\"create_raw\",\"factory_method\":\"createPackage\",\"name\":\"Activities\"},"
                + "{\"id\":\"c\",\"op\":\"move_model\",\"model\":\"uc1\",\"parent\":{\"ref\":\"p\"}}]");

        assertTrue(valid(result), result.toString());
    }

    @Test
    void movingIntoItselfOrItsOwnSubtreeIsRefused() {
        IProject project = refiling().project();

        assertFalse(valid(validate(project, "[{\"id\":\"a\",\"op\":\"move_model\",\"model\":\"sys\",\"parent\":\"uc1\"}]")));
        assertFalse(valid(validate(project, "[{\"id\":\"a\",\"op\":\"move_model\",\"model\":\"sys\",\"parent\":\"sys\"}]")));
    }

    @Test
    void exactlyOneThingAndAKnownParentAreRequired() {
        IProject project = refiling().project();

        assertFalse(valid(validate(project, "[{\"id\":\"a\",\"op\":\"move_model\",\"parent\":\"req\"}]")));
        assertFalse(valid(validate(project,
                "[{\"id\":\"a\",\"op\":\"move_model\",\"model\":\"reqA\",\"diagram\":\"d\",\"parent\":\"req\"}]")));
        assertFalse(valid(validate(project, "[{\"id\":\"a\",\"op\":\"move_model\",\"model\":\"reqA\",\"parent\":\"nope\"}]")));
        assertFalse(valid(validate(project, "[{\"id\":\"a\",\"op\":\"move_model\",\"model\":\"nope\",\"parent\":\"req\"}]")));
    }

    @Test
    void subtreeCheckWalksTheWholeAncestorChain() {
        Tree tree = refiling();
        tree.model("deep", "Package", "uc1");
        IProject project = tree.project();

        assertTrue(PlanValidator.insideItself(project, "sys", "deep"));
        assertFalse(PlanValidator.insideItself(project, "reqA", "deep"));
    }

    @Test
    void undoToTheRootDetachesTheElement() {
        Tree tree = refiling();
        IModelElement moved = tree.byId.get("reqA");
        tree.byId.get("req").addChild(moved);

        BatchApplier.moveToRoot(tree.project(), moved);

        assertNull(moved.getParent());
        assertSame(moved, tree.byId.get("reqA"));
    }

    @Test
    void undoToTheRootFailsLoudlyWhenVpWouldDeleteTheElement() {
        Tree tree = refiling();
        tree.removeDeletes = true;
        IModelElement moved = tree.byId.get("reqA");
        tree.byId.get("req").addChild(moved);

        assertThrows(IllegalStateException.class, () -> BatchApplier.moveToRoot(tree.project(), moved));
    }
}

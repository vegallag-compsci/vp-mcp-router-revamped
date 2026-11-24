package vpmcp.write;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.vp.plugin.ApplicationManager;
import com.vp.plugin.DiagramManager;
import com.vp.plugin.diagram.IConnectorUIModel;
import com.vp.plugin.diagram.ICaptionUIModel;
import com.vp.plugin.diagram.IDiagramElement;
import com.vp.plugin.diagram.IDiagramUIModel;
import com.vp.plugin.diagram.IShapeUIModel;
import com.vp.plugin.model.IModelElement;
import com.vp.plugin.model.IRelationship;
import com.vp.plugin.model.IProject;
import com.vp.plugin.model.factory.IModelElementFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import vpmcp.vp.VpLog;

/**
 * Executes a validated batch against the open project. The plan is
 * re-validated immediately before the first mutation (preview results may
 * be stale). On failure, completed ops are compensated in reverse order
 * (saga): creations are deleted, deletions are final and only reported.
 * Compensation is best-effort; every step lands in the audit log.
 * Nothing here saves the project; the user saves in VP.
 */
public final class BatchApplier {

    private BatchApplier() {
    }

    public static JsonObject apply(IProject project, JsonArray ops) {
        return apply(project, ops, TypeTiers.verifiedOnly());
    }

    /** Re-validates with the same tiers preview used, then executes. */
    public static JsonObject apply(IProject project, JsonArray ops, TypeTiers tiers) {
        return apply(project, ops, tiers, null);
    }

    /**
     * As {@link #apply(IProject, JsonArray, TypeTiers)}; when the batch fully
     * succeeds, its compensations (in apply order) are handed to
     * {@code undoSink} so the change journal can revert it later (ADR-0033).
     */
    public static JsonObject apply(IProject project, JsonArray ops, TypeTiers tiers,
            List<Compensation> undoSink) {
        JsonObject validation = PlanValidator.validate(project, ops, tiers);
        JsonArray applied = new JsonArray();
        JsonArray compensated = new JsonArray();
        JsonArray errors = new JsonArray();
        if (!validation.get("valid").getAsBoolean()) {
            return result(false, validation, applied, compensated, copyErrors(validation));
        }

        State state = new State(project, ApplicationManager.instance().getDiagramManager(),
                IModelElementFactory.instance());
        List<Compensation> compensations = new ArrayList<>();
        for (JsonElement item : ops) {
            JsonObject op = item.getAsJsonObject();
            String id = op.get("id").getAsString();
            try {
                applied.add(executeOne(state, op, id, compensations));
            } catch (RuntimeException failure) {
                VpLog.error("APPLY failed id=" + id, failure);
                errors.add(failureEntry(id, failure.toString()));
                compensate(compensations, compensated);
                break;
            }
        }
        if (errors.size() == 0 && undoSink != null) {
            undoSink.addAll(compensations);
        }
        return result(!applied.isEmpty(), validation, applied, compensated, errors);
    }

    private static void compensate(List<Compensation> compensations, JsonArray compensated) {
        for (int index = compensations.size() - 1; index >= 0; index--) {
            Compensation compensation = compensations.get(index);
            try {
                compensation.run();
                compensated.add(compensatedEntry(compensation.id, true, null));
                VpLog.info("COMPENSATE ok id=" + compensation.id);
            } catch (RuntimeException failure) {
                compensated.add(compensatedEntry(compensation.id, false, failure.toString()));
                VpLog.info("COMPENSATE failed id=" + compensation.id + ": " + failure);
            }
        }
    }

    private static JsonObject executeOne(State state, JsonObject op, String id, List<Compensation> compensations) {
        switch (op.get("op").getAsString()) {
            case "create_diagram":
                return createDiagram(state, op, id, compensations);
            case "create_element":
                return createElement(state, op, id, compensations);
            case "connect":
                return connect(state, op, id, compensations);
            case "duplicate_diagram":
                return duplicateDiagram(state, op, id, compensations);
            case "add_member":
                return addMember(state, op, id, compensations);
            case "update_element":
                return updateElement(state, op, id, compensations);
            case "update_member":
                return updateMember(state, op, id, compensations);
            case "style_element":
                return styleElement(state, op, id, compensations);
            case "create_raw":
                return createRaw(state, op, id, compensations);
            case "move_element":
                return moveElement(state, op, id, compensations);
            case "route_connector":
                return routeConnector(state, op, id, compensations);
            case "show_element":
                return showElement(state, op, id, compensations);
            case "move_model":
                return moveModel(state, op, id, compensations);
            case "delete_model":
                return deleteModel(state, op, id);
            case "delete_diagram":
                return deleteDiagram(state, op, id);
            case "delete_element":
                return deleteElement(state, op, id);
            default:
                throw new IllegalStateException("Unvalidated op \"" + op.get("op").getAsString() + "\".");
        }
    }

    private static JsonObject createDiagram(State state, JsonObject op, String id,
            List<Compensation> compensations) {
        IDiagramUIModel diagram = state.diagrams.createDiagram(op.get("diagram_type").getAsString());
        diagram.setName(op.get("name").getAsString().trim());
        state.diagrams.openDiagram(diagram);
        state.diagramsByPlanId.put(id, diagram);
        compensations.add(new Compensation(id, () -> diagram.delete()));
        VpLog.info("APPLY create_diagram id=" + id + " vp_id=" + diagram.getId());
        return appliedEntry(id, "diagram", diagram.getId(), diagram.getName());
    }

    private static JsonObject createElement(State state, JsonObject op, String id,
            List<Compensation> compensations) {
        IDiagramUIModel diagram = requireDiagram(state, op.get("diagram"));
        String modelType = op.get("model_type").getAsString();
        JsonElement nameValue = op.get("name");
        String name = nameValue == null || nameValue.isJsonNull() ? "" : nameValue.getAsString().trim();
        boolean unnamed = name.isEmpty();
        IModelElement model = newElement(state.factory, modelType);
        unsyncTable(model);
        if (!unnamed) {
            model.setName(name);
        }
        IDiagramElement first = state.diagrams.createDiagramElement(diagram, model);
        IModelElement placed = model;
        IDiagramElement view = first;
        if (view == null) {
            // Some types (lifelines) refuse model-first placement; the diagram
            // creates the view with its own model instead.
            String shape = VIEW_FIRST_SHAPES.getOrDefault(modelType, modelType);
            view = diagram.createDiagramElement(shape);
            if (view == null) {
                throw new IllegalStateException(
                        "Cannot place \"" + modelType + "\" on this diagram.");
            }
            if (view.getModelElement() != null) {
                placed = view.getModelElement();
            }
        }
        if (!unnamed && !name.equals(placed.getName())) {
            // Some types (DB tables) drop a pre-placement name; re-assert it.
            placed.setName(name);
        }
        int gx = number(op, "x", 10);
        int gy = number(op, "y", 10);
        int gw = number(op, "width", 80);
        int gh = number(op, "height", 40);
        view.setBounds(gx, gy, gw, gh);
        ICaptionUIModel freshCaption = view.getCaptionUIModel();
        if (freshCaption != null) {
            int[] caption = freshCaptionBounds(modelType, gx, gy, gw, gh,
                    freshCaption.getWidth(), freshCaption.getHeight());
            if (caption != null) {
                freshCaption.setBounds(caption[0], caption[1], caption[2], caption[3]);
            }
        }
        state.views.put(id, view);
        state.models.put(id, placed);
        state.owners.put(view.getId(), diagram);
        final IDiagramElement target = view;
        final IModelElement kept = placed;
        compensations.add(new Compensation(id, () -> deleteView(diagram, target, kept)));
        if (placed != model) {
            dropOrphan(model);
        }
        String containerNote = null;
        JsonElement containerRef = op.get("container");
        if (containerRef != null && !containerRef.isJsonNull()) {
            containerNote = nestInContainer(state, containerRef, view, placed, gx, gy, gw, gh);
        }
        if (NAME_REDRAW_TYPES.contains(modelType)) {
            redrawName(placed, name);
        }
        String labelNote = unnamed ? hideDefaultName(view, placed) : null;
        VpLog.info("APPLY create_element id=" + id + " vp_id=" + view.getId());
        // vp_id is the model id (the stable identity, matching create_raw);
        // view_id is what move/style/delete_element and add_member want.
        JsonObject placedEntry = appliedEntry(id, "element", placed.getId(), placed.getName());
        placedEntry.addProperty("view_id", view.getId());
        if (containerRef != null && !containerRef.isJsonNull()) {
            placedEntry.addProperty("container_view_id",
                    requireEndpoint(state, containerRef).view.getId());
            if (containerNote != null) {
                placedEntry.addProperty("container_note", containerNote);
            }
        }
        if (labelNote != null) {
            placedEntry.addProperty("label_note", labelNote);
        }
        if (!unnamed && !name.equals(placed.getName())) {
            placedEntry.addProperty("name_warning",
                    "VP kept \"" + placed.getName() + "\" instead of \"" + name + "\"."
                            + duplicateNameHint(state.project, placed, name));
        }
        String userId = placed instanceof com.vp.plugin.model.IHasChildrenBaseModelElement
                ? ((com.vp.plugin.model.IHasChildrenBaseModelElement) placed).getUserID() : null;
        if (userId != null && !userId.isEmpty()) {
            // VP's auto-number (REQ001, UC303); a revert does not give it back (live 2026-11-20).
            placedEntry.addProperty("user_id", userId);
        }
        return placedEntry;
    }

    /**
     * Nests a fresh view inside a container shape (ADR-0029): the view becomes
     * a child of the container view, and the model a child of the container
     * model, matching what a drop into a System boundary does in the UI. The
     * view nesting is required (failure throws, so the batch compensates);
     * the model nesting is best-effort and reported as a note when VP refuses
     * it. Bounds are re-asserted afterwards in absolute diagram coordinates.
     */
    private static String nestInContainer(State state, JsonElement containerRef, IDiagramElement view,
            IModelElement model, int x, int y, int width, int height) {
        Endpoint container = requireEndpoint(state, containerRef);
        if (!(view instanceof IShapeUIModel)) {
            throw new IllegalStateException("Only shapes can go inside a container.");
        }
        IShapeUIModel shape = (IShapeUIModel) view;
        if (!container.view.addChild(shape)) {
            IDiagramElement parent = shape.getParent();
            if (parent == null || !container.view.getId().equals(parent.getId())) {
                throw new IllegalStateException("VP refused to nest the shape inside container '"
                        + container.view.getId() + "'.");
            }
        }
        shape.setBounds(x, y, width, height);
        String note = null;
        try {
            if (model.getParent() == null || !container.model.getId().equals(model.getParent().getId())) {
                container.model.addChild(model);
            }
            if (model.getParent() == null || !container.model.getId().equals(model.getParent().getId())) {
                note = "Shape is nested, but VP kept the model outside '" + container.model.getName() + "'.";
            }
        } catch (RuntimeException refused) {
            note = "Shape is nested, but VP refused the model nesting: " + refused;
        }
        return note;
    }

    /**
     * Why a name did not stick, when the cause is a sibling: VP silently
     * refuses a name another element of the same type already has under the
     * same owner (live 2026-11-20: a second "Board shows status" requirement
     * stayed "Requirement"). Empty when no such sibling exists.
     */
    static String duplicateNameHint(IProject project, IModelElement model, String wanted) {
        IModelElement[] all = project == null ? null : project.toAllLevelModelElementArray();
        if (all == null || wanted == null) {
            return "";
        }
        IModelElement owner = model.getParent();
        for (IModelElement other : all) {
            if (other == null || other.getId().equals(model.getId()) || !wanted.equals(other.getName())
                    || !java.util.Objects.equals(other.getModelType(), model.getModelType())) {
                continue;
            }
            IModelElement otherOwner = other.getParent();
            boolean sameOwner = owner == null ? otherOwner == null
                    : otherOwner != null && owner.getId().equals(otherOwner.getId());
            if (sameOwner) {
                return " Another " + model.getModelType() + " named \"" + wanted + "\" (" + other.getId()
                        + ") already exists " + (owner == null ? "at the project root" : "in '" + owner.getName()
                        + "'") + ", and VP refuses duplicates there: pick another name, or reuse that element "
                        + "(show_element).";
            }
        }
        return "";
    }

    /** Fresh tables follow entity naming by default; opt out so setName sticks. */
    private static void unsyncTable(IModelElement model) {
        if (model instanceof com.vp.plugin.model.IDBTable) {
            com.vp.plugin.model.IDBTable table = (com.vp.plugin.model.IDBTable) model;
            table.setSyncType(com.vp.plugin.model.IDBTable.SYNC_TYPE_NOT_SYNC);
            table.setOrmSyncState(com.vp.plugin.model.IDBTable.ORM_SYNC_STATE_NOT_SYNC);
        }
    }

    private static void dropOrphan(IModelElement model) {
        try {
            model.delete();
        } catch (RuntimeException leftover) {
            VpLog.info("ORPHAN kept: " + leftover);
        }
    }

    private static JsonObject connect(State state, JsonObject op, String id, List<Compensation> compensations) {
        IDiagramUIModel diagram = requireDiagram(state, op.get("diagram"));
        String relType = op.get("rel_type").getAsString();
        Endpoint from = requireEndpoint(state, op.get("from"));
        Endpoint to = requireEndpoint(state, op.get("to"));
        IModelElement relModel;
        IDiagramElement connector;
        if ("ForeignKey".equals(relType) || "DBForeignKey".equals(relType)) {
            // Model-first returns no view for ER foreign keys; the typed
            // overload creates the connector and its model together.
            connector = state.diagrams.createConnector(diagram, "DBForeignKey", from.view, to.view,
                    toPointArray(op.get("points")));
            relModel = connector == null ? null : connector.getModelElement();
            if (relModel == null) {
                throw new IllegalStateException("VP refused to create a " + relType + " connector");
            }
        } else {
            relModel = newRelationship(state.factory, relType);
            if (relModel instanceof IRelationship) {
                // Messages are not relationships; their views carry the endpoints.
                IRelationship rel = (IRelationship) relModel;
                rel.setFrom(from.model);
                rel.setTo(to.model);
            }
            connector = state.diagrams.createConnector(diagram, relModel, from.view,
                    to.view, toPointArray(op.get("points")));
            if (connector == null) {
                throw new IllegalStateException("VP refused to place a " + relType + " connector");
            }
        }
        if (op.has("name") && op.get("name").isJsonPrimitive()) {
            relModel.setName(op.get("name").getAsString());
        }
        boolean rerouted = connector instanceof IConnectorUIModel
                && enforcePath((IConnectorUIModel) connector, toPointArray(op.get("points")));
        pinMember(connector, op.get("from_member"), true);
        pinMember(connector, op.get("to_member"), false);
        state.views.put(id, connector);
        state.models.put(id, relModel);
        state.owners.put(connector.getId(), diagram);
        compensations.add(new Compensation(id, () -> deleteView(diagram, connector, relModel)));
        VpLog.info("APPLY connect id=" + id + " vp_id=" + connector.getId()
                + (rerouted ? " path=reapplied" : ""));
        JsonObject entry = appliedEntry(id, "relationship", relModel.getId(), relModel.getName());
        entry.addProperty("view_id", connector.getId());
        if (op.has("points") && connector instanceof IConnectorUIModel) {
            java.awt.Point[] landed = ((IConnectorUIModel) connector).getPoints();
            entry.addProperty("points", landed == null ? 0 : landed.length);
        }
        applyLinkEnds(relModel, op, entry);
        return entry;
    }

    /**
     * Relationship-end properties set right after the connector exists:
     * multiplicities for both ER keys and UML associations, navigability for
     * associations, identifying for foreign keys. A missing end means VP did
     * not build one; the property is then absent from the entry.
     */
    private static void applyLinkEnds(IModelElement relModel, JsonObject op, JsonObject entry) {
        if (relModel instanceof com.vp.plugin.model.IDBForeignKey) {
            com.vp.plugin.model.IDBForeignKey foreignKey =
                    (com.vp.plugin.model.IDBForeignKey) relModel;
            String from = stringField(op, "from_multiplicity");
            if (from != null) {
                foreignKey.setFromMultiplicity(from);
                entry.addProperty("from_multiplicity", foreignKey.getFromMultiplicity());
            }
            String to = stringField(op, "to_multiplicity");
            if (to != null) {
                foreignKey.setToMultiplicity(to);
                entry.addProperty("to_multiplicity", foreignKey.getToMultiplicity());
            }
            JsonElement identifying = op.get("identifying");
            if (identifying != null && !identifying.isJsonNull()) {
                foreignKey.setIdentifying(identifying.getAsBoolean());
                entry.addProperty("identifying", foreignKey.isIdentifying());
            }
            return;
        }
        if (relModel instanceof com.vp.plugin.model.IEndRelationship) {
            com.vp.plugin.model.IEndRelationship ends =
                    (com.vp.plugin.model.IEndRelationship) relModel;
            applyAssociationEnd(ends.getFromEnd(), op, "from", entry);
            applyAssociationEnd(ends.getToEnd(), op, "to", entry);
        }
    }

    private static void applyAssociationEnd(com.vp.plugin.model.IRelationshipEnd end, JsonObject op,
            String prefix, JsonObject entry) {
        if (!(end instanceof com.vp.plugin.model.IAssociationEnd)) {
            return;
        }
        com.vp.plugin.model.IAssociationEnd associationEnd =
                (com.vp.plugin.model.IAssociationEnd) end;
        String multiplicity = stringField(op, prefix + "_multiplicity");
        if (multiplicity != null) {
            associationEnd.setMultiplicity(multiplicity);
            entry.addProperty(prefix + "_multiplicity", associationEnd.getMultiplicity());
        }
        String aggregation = stringField(op, prefix + "_aggregation");
        if (aggregation != null) {
            associationEnd.setAggregationKind(aggregation);
            entry.addProperty(prefix + "_aggregation", associationEnd.getAggregationKind());
        }
        JsonElement navigable = op.get(prefix + "_navigable");
        if (navigable != null && !navigable.isJsonNull()) {
            associationEnd.setNavigable(navigable.getAsBoolean()
                    ? com.vp.plugin.model.IAssociationEnd.NAVIGABLE_NAVIGABLE
                    : com.vp.plugin.model.IAssociationEnd.NAVIGABLE_NAV_NON_NAVIGABLE);
            entry.addProperty(prefix + "_navigable", associationEnd.getNavigable());
        }
    }

    private static String stringField(JsonObject op, String name) {
        JsonElement value = op.get(name);
        if (value == null || !value.isJsonPrimitive()) {
            return null;
        }
        return value.getAsString();
    }

    /**
     * Shallow copy: fresh views on the same-type diagram, shared models.
     * Additive trials on the copy are safe; edits to shared model properties
     * leak to the source, and deleting the copy never deletes models.
     */
    private static JsonObject duplicateDiagram(State state, JsonObject op, String id,
            List<Compensation> compensations) {
        IDiagramUIModel src = requireDiagram(state, op.get("diagram"));
        String name = op.get("name").getAsString().trim();
        IDiagramUIModel copy = state.diagrams.createDiagram(src.getType());
        copy.setName(name);
        state.diagrams.openDiagram(copy);
        state.diagramsByPlanId.put(id, copy);
        Map<String, IDiagramElement> clones = new HashMap<>();
        int shapes = 0;
        int connectors = 0;
        int skipped = 0;
        IDiagramElement[] elements = src.toDiagramElementArray();
        if (elements != null) {
            for (IDiagramElement view : elements) {
                if (view == null || view instanceof IConnectorUIModel) {
                    continue;
                }
                IModelElement model = view.getModelElement();
                if (model == null) {
                    skipped++;
                    continue;
                }
                IDiagramElement clone = state.diagrams.createDiagramElement(copy, model);
                clone.setBounds(view.getX(), view.getY(), view.getWidth(), view.getHeight());
                copyCaption(view, clone);
                clones.put(view.getId(), clone);
                shapes++;
            }
            List<IConnectorUIModel> pending = new ArrayList<>();
            for (IDiagramElement view : elements) {
                if (view instanceof IConnectorUIModel) {
                    pending.add((IConnectorUIModel) view);
                }
            }
            while (!pending.isEmpty()) {
                int progressed = 0;
                java.util.Iterator<IConnectorUIModel> it = pending.iterator();
                while (it.hasNext()) {
                    IConnectorUIModel link = it.next();
                    IDiagramElement from = remapEnd(link.getFromShape(), link.getFromConnector(), clones);
                    IDiagramElement to = remapEnd(link.getToShape(), link.getToConnector(), clones);
                    IModelElement relModel = link.getModelElement();
                    if (from == null || to == null || relModel == null) {
                        continue;
                    }
                    IDiagramElement clone =
                            state.diagrams.createConnector(copy, relModel, from, to, link.getPoints());
                    if (clone instanceof IConnectorUIModel) {
                        IConnectorUIModel cloneLink = (IConnectorUIModel) clone;
                        enforcePath(cloneLink, link.getPoints());
                        if (link.getFromMemberId() != null) {
                            cloneLink.setFromMemberId(link.getFromMemberId());
                        }
                        if (link.getToMemberId() != null) {
                            cloneLink.setToMemberId(link.getToMemberId());
                        }
                    }
                    copyCaption(link, clone);
                    clones.put(link.getId(), clone);
                    it.remove();
                    connectors++;
                    progressed++;
                }
                if (progressed == 0) {
                    skipped += pending.size();
                    break;
                }
            }
        }
        compensations.add(new Compensation(id, () -> copy.delete()));
        VpLog.info("APPLY duplicate_diagram id=" + id + " vp_id=" + copy.getId()
                + " shapes=" + shapes + " connectors=" + connectors + " skipped=" + skipped);
        JsonObject entry = appliedEntry(id, "diagram", copy.getId(), name);
        entry.addProperty("copied_shapes", shapes);
        entry.addProperty("copied_connectors", connectors);
        entry.addProperty("skipped", skipped);
        return entry;
    }

    private static IDiagramElement remapEnd(IShapeUIModel shape, IConnectorUIModel connector,
            Map<String, IDiagramElement> clones) {
        if (shape != null) {
            return clones.get(shape.getId());
        }
        if (connector != null) {
            return clones.get(connector.getId());
        }
        return null;
    }

    private static void copyCaption(IDiagramElement src, IDiagramElement dst) {
        try {
            ICaptionUIModel from = src.getCaptionUIModel();
            ICaptionUIModel to = dst.getCaptionUIModel();
            if (from != null && to != null) {
                to.setBounds(from.getX(), from.getY(), from.getWidth(), from.getHeight());
            }
        } catch (RuntimeException cosmetic) {
            VpLog.info("CAPTION copy skipped: " + cosmetic);
        }
    }

    /** Waypoints for connect; null when the op carries no points. Pure JSON, no VP. */
    public static java.awt.Point[] toPointArray(JsonElement points) {
        if (points == null || points.isJsonNull()) {
            return null;
        }
        JsonArray array = points.getAsJsonArray();
        java.awt.Point[] out = new java.awt.Point[array.size()];
        for (int index = 0; index < array.size(); index++) {
            JsonObject point = array.get(index).getAsJsonObject();
            out[index] = new java.awt.Point(point.get("x").getAsInt(), point.get("y").getAsInt());
        }
        return out;
    }

    /**
     * Containment writes: attributes, operations, columns. The adder is
     * resolved from the child's interface (addAttribute, addDBColumn…),
     * so new member kinds need no new code.
     */
    private static JsonObject addMember(State state, JsonObject op, String id,
            List<Compensation> compensations) {
        Endpoint parent = requireEndpoint(state, op.get("parent"));
        String memberType = op.get("member_type").getAsString();
        IModelElement child = newElement(state.factory, memberType);
        String name = op.get("name").getAsString().trim();
        child.setName(name);
        setMemberType(child, op.get("type"), id);
        attachMember(parent.model, child, memberType, id);
        JsonObject entry = appliedEntry(id, "member", child.getId(), name);
        applyNewMemberFields(child, op, entry);
        state.models.put(id, child);
        compensations.add(new Compensation(id, () -> detachMember(parent.model, child, memberType)));
        VpLog.info("APPLY add_member id=" + id + " child=" + child.getId());
        return entry;
    }

    /**
     * Field initialization for a freshly attached member. Reuses the update
     * field writers so create and update share one path (return_type used to
     * be dropped here); the snapshot is discarded because compensation
     * detaches the whole member. Package-visible for unit tests —
     * BatchApplier.apply needs live VP singletons.
     */
    static void applyNewMemberFields(IModelElement child, JsonObject op, JsonObject entry) {
        JsonObject snapshot = new JsonObject();
        if (child instanceof com.vp.plugin.model.IAttribute) {
            applyAttribute((com.vp.plugin.model.IAttribute) child, op, entry, snapshot);
        } else if (child instanceof com.vp.plugin.model.IOperation) {
            applyOperation((com.vp.plugin.model.IOperation) child, op, entry, snapshot);
        } else if (child instanceof com.vp.plugin.model.IDBColumn) {
            applyColumn((com.vp.plugin.model.IDBColumn) child, op, entry, snapshot);
        }
        JsonElement type = op.get("type");
        if (type != null && !type.isJsonNull() && !entry.has("type")) {
            // setMemberType already applied it (it throws on failure) via a
            // setter outside the kind writers; echo the requested value so it
            // is not misreported as skipped. Unverified tier: read back.
            entry.addProperty("type", type.getAsString());
        }
        List<String> skipped = new ArrayList<>();
        for (String field : new String[] {"type", "visibility", "multiplicity",
                "initial_value", "return_type", "parameters", "length", "nullable",
                "primary_key", "unique"}) {
            if (op.get(field) != null && !op.get(field).isJsonNull()
                    && !entry.has(field)) {
                skipped.add(field);
            }
        }
        if (!skipped.isEmpty()) {
            JsonArray skippedFields = new JsonArray();
            skipped.forEach(skippedFields::add);
            entry.add("skipped_fields", skippedFields);
        }
    }

    /**
     * Property mutation with an old-value snapshot: name, documentation and
     * stereotypes are restorable, unlike deletions. Stereotypes replace all:
     * current ones not kept are removed, new ones added. VP's silent name
     * vetoes (ADR-0015) surface as a name_warning on the applied entry.
     */
    private static JsonObject updateElement(State state, JsonObject op, String id,
            List<Compensation> compensations) {
        IModelElement model = requireModel(state, op.get("model"));
        String oldName = model.getName();
        String oldDocumentation = model.getDocumentation();
        List<String> oldStereotypes = stereotypeNames(model);
        JsonElement taggedValues = op.get("tagged_values");
        JsonObject wantedTags = taggedValues != null && taggedValues.isJsonObject()
                ? taggedValues.getAsJsonObject() : null;
        Map<String, String> oldTags = wantedTags == null ? Map.of()
                : TaggedValueWriter.snapshot(model, wantedTags);
        compensations.add(new Compensation(id, () -> {
            restoreSnapshot(model, oldName, oldDocumentation, oldStereotypes);
            if (!oldTags.isEmpty()) {
                TaggedValueWriter.restore(model, oldTags);
            }
        }));

        JsonObject entry = appliedEntry(id, "model", model.getId(), model.getName());
        JsonElement name = op.get("name");
        if (name != null && !name.isJsonNull()) {
            String want = name.getAsString().trim();
            if (want.equals(model.getName()) && NAME_REDRAW_TYPES.contains(model.getModelType())) {
                // Same name on an action, lane or boundary: VP only draws a
                // name that changes, so this redraws a blank label (issue #11).
                redrawName(model, want);
                entry.addProperty("label_note", "Renamed away and back so VP redraws the name.");
            } else {
                model.setName(want);
            }
            if (!want.equals(model.getName())) {
                entry.addProperty("name_warning",
                        "VP kept \"" + model.getName() + "\" instead of \"" + want + "\"."
                                + duplicateNameHint(state.project, model, want));
            }
            entry.addProperty("name", model.getName());
        }
        JsonElement documentation = op.get("documentation");
        if (documentation != null && !documentation.isJsonNull()) {
            model.setDocumentation(documentation.getAsString());
            entry.addProperty("documentation", model.getDocumentation());
        }
        JsonElement stereotypes = op.get("stereotypes");
        if (stereotypes != null && !stereotypes.isJsonNull()) {
            List<String> keep = new ArrayList<>();
            for (JsonElement item : stereotypes.getAsJsonArray()) {
                keep.add(item.getAsString().trim());
            }
            for (String current : stereotypeNames(model)) {
                if (!keep.contains(current)) {
                    model.removeStereotype(current);
                }
            }
            for (String wanted : keep) {
                if (!stereotypeNames(model).contains(wanted)) {
                    model.addStereotype(wanted);
                }
            }
            JsonArray applied = new JsonArray();
            stereotypeNames(model).forEach(applied::add);
            entry.add("stereotypes", applied);
        }
        if (wantedTags != null) {
            // Preview checks existing models; a model made earlier in this batch is checked here.
            String tagProblem = PlanValidator.tagNameProblem(wantedTags.keySet(), model.getModelType(),
                    PlanValidator.tagNames(model));
            if (tagProblem != null) {
                throw new IllegalStateException(tagProblem);
            }
            JsonObject tags = new TaggedValueWriter(state.factory).apply(model, wantedTags);
            entry.add("tagged_values", tags.get("applied"));
            if (tags.getAsJsonArray("warnings").size() > 0) {
                entry.add("tagged_value_warnings", tags.get("warnings"));
            }
        }
        JsonElement requirement = op.get("requirement");
        if (requirement != null && requirement.isJsonObject()) {
            if (!(model instanceof com.vp.plugin.model.IRequirement)) {
                throw new IllegalStateException("\"requirement\" fields only apply to a Requirement; '"
                        + model.getName() + "' is a " + model.getModelType() + ".");
            }
            com.vp.plugin.model.IRequirement req = (com.vp.plugin.model.IRequirement) model;
            JsonObject before = RequirementFields.read(req);
            compensations.add(new Compensation(id, () -> RequirementFields.write(req, before)));
            RequirementFields.write(req, requirement.getAsJsonObject());
            JsonObject kept = RequirementFields.read(req);
            JsonObject shown = new JsonObject();
            for (String key : requirement.getAsJsonObject().keySet()) {
                shown.add(key, kept.get(key));
                String want = requirement.getAsJsonObject().get(key).getAsString();
                if (!want.equals(kept.get(key).isJsonNull() ? "" : kept.get(key).getAsString())) {
                    entry.addProperty("requirement_warning", "VP kept " + key + " = \"" + kept.get(key)
                            + "\" instead of \"" + want + "\".");
                }
            }
            entry.add("requirement", shown);
        }
        if (model instanceof com.vp.plugin.model.IRequirement && documentation != null
                && !documentation.isJsonNull()) {
            // Live: notes put in a requirement's documentation appeared on its Text line.
            String text = ((com.vp.plugin.model.IRequirement) model).getText();
            if (text != null && text.equals(model.getDocumentation())) {
                entry.addProperty("requirement_note", "VP shows a requirement's documentation as its Text "
                        + "line: this documentation is now the box's Text.");
            }
        }
        VpLog.info("APPLY update_element id=" + id + " model=" + model.getId());
        return entry;
    }

    private static List<String> stereotypeNames(IModelElement model) {
        List<String> names = new ArrayList<>();
        com.vp.plugin.model.IStereotype[] applied = model.toStereotypeModelArray();
        if (applied != null) {
            for (com.vp.plugin.model.IStereotype stereotype : applied) {
                if (stereotype != null) {
                    names.add(stereotype.getName());
                }
            }
        }
        return names;
    }

    private static void restoreSnapshot(IModelElement model, String name, String documentation,
            List<String> stereotypes) {
        model.setName(name);
        model.setDocumentation(documentation);
        for (String current : stereotypeNames(model)) {
            if (!stereotypes.contains(current)) {
                model.removeStereotype(current);
            }
        }
        for (String wanted : stereotypes) {
            if (!stereotypeNames(model).contains(wanted)) {
                model.addStereotype(wanted);
            }
        }
    }

    /**
     * Member mutation with an old-value snapshot: fields apply by member kind
     * (Attribute: type/visibility/multiplicity/initial_value; Operation:
     * return_type/visibility/parameters-as-full-replacement; DBColumn:
     * type/length/nullable). Kind-inapplicable fields are ignored with a
     * skipped_fields note rather than failing the batch.
     */
    private static JsonObject updateMember(State state, JsonObject op, String id,
            List<Compensation> compensations) {
        IModelElement member = requireModel(state, op.get("member"));
        List<String> skipped = new ArrayList<>();

        JsonObject entry = appliedEntry(id, "member", member.getId(), member.getName());
        JsonObject snapshot = new JsonObject();
        compensations.add(new Compensation(id, () -> restoreMember(member, snapshot)));

        applyCommonFields(member, op, entry, snapshot);
        if (member instanceof com.vp.plugin.model.IAttribute) {
            applyAttribute((com.vp.plugin.model.IAttribute) member, op, entry, snapshot);
        } else if (member instanceof com.vp.plugin.model.IOperation) {
            applyOperation((com.vp.plugin.model.IOperation) member, op, entry, snapshot);
        } else if (member instanceof com.vp.plugin.model.IDBColumn) {
            applyColumn((com.vp.plugin.model.IDBColumn) member, op, entry, snapshot);
        }
        for (String field : new String[] {"type", "visibility", "multiplicity",
                "initial_value", "return_type", "parameters", "length", "nullable",
                "primary_key", "unique"}) {
            if (op.get(field) != null && !op.get(field).isJsonNull()
                    && !entry.has(field)) {
                skipped.add(field);
            }
        }
        if (!skipped.isEmpty()) {
            JsonArray skippedFields = new JsonArray();
            skipped.forEach(skippedFields::add);
            entry.add("skipped_fields", skippedFields);
        }
        VpLog.info("APPLY update_member id=" + id + " member=" + member.getId());
        return entry;
    }

    private static void applyCommonFields(IModelElement member, JsonObject op, JsonObject entry,
            JsonObject snapshot) {
        JsonElement name = op.get("name");
        if (name != null && !name.isJsonNull()) {
            snapshot.addProperty("name", member.getName());
            String want = name.getAsString().trim();
            member.setName(want);
            entry.addProperty("name", member.getName());
            if (!want.equals(member.getName())) {
                entry.addProperty("name_warning",
                        "VP kept \"" + member.getName() + "\" instead of \"" + want + "\".");
            }
        }
    }

    private static void applyAttribute(com.vp.plugin.model.IAttribute attribute, JsonObject op,
            JsonObject entry, JsonObject snapshot) {
        JsonElement type = op.get("type");
        if (type != null && !type.isJsonNull()) {
            snapshot.addProperty("type", attribute.getTypeAsString());
            attribute.setType(type.getAsString());
            entry.addProperty("type", attribute.getTypeAsString());
        }
        JsonElement visibility = op.get("visibility");
        if (visibility != null && !visibility.isJsonNull()) {
            snapshot.addProperty("visibility", attribute.getVisibility());
            attribute.setVisibility(visibility.getAsString());
            entry.addProperty("visibility", attribute.getVisibility());
        }
        JsonElement multiplicity = op.get("multiplicity");
        if (multiplicity != null && !multiplicity.isJsonNull()) {
            snapshot.addProperty("multiplicity", attribute.getMultiplicity());
            attribute.setMultiplicity(multiplicity.getAsString());
            entry.addProperty("multiplicity", attribute.getMultiplicity());
        }
        JsonElement initialValue = op.get("initial_value");
        if (initialValue != null && !initialValue.isJsonNull()) {
            snapshot.addProperty("initial_value", attribute.getInitialValueAsString());
            attribute.setInitialValue(initialValue.getAsString());
            entry.addProperty("initial_value", attribute.getInitialValueAsString());
        }
    }

    private static void applyOperation(com.vp.plugin.model.IOperation operation, JsonObject op,
            JsonObject entry, JsonObject snapshot) {
        JsonElement returnType = op.get("return_type");
        if (returnType != null && !returnType.isJsonNull()) {
            snapshot.addProperty("return_type", operation.getReturnTypeAsString());
            operation.setReturnType(returnType.getAsString());
            entry.addProperty("return_type", operation.getReturnTypeAsString());
        }
        JsonElement visibility = op.get("visibility");
        if (visibility != null && !visibility.isJsonNull()) {
            snapshot.addProperty("visibility", operation.getVisibility());
            operation.setVisibility(visibility.getAsString());
            entry.addProperty("visibility", operation.getVisibility());
        }
        JsonElement parameters = op.get("parameters");
        if (parameters != null && !parameters.isJsonNull()) {
            JsonArray before = new JsonArray();
            com.vp.plugin.model.IParameter[] existing = operation.toParameterArray();
            if (existing != null) {
                for (com.vp.plugin.model.IParameter parameter : existing) {
                    before.add(parameterSnapshot(parameter));
                }
            }
            snapshot.add("parameters", before);

            JsonArray wanted = parameters.getAsJsonArray();
            com.vp.plugin.model.IParameter[] slots =
                    existing == null ? new com.vp.plugin.model.IParameter[0] : existing;
            for (int index = 0; index < wanted.size(); index++) {
                com.vp.plugin.model.IParameter parameter;
                if (index < slots.length) {
                    parameter = slots[index];
                } else {
                    parameter = operation.createParameter();
                }
                applyParameterFields(parameter, wanted.get(index).getAsJsonObject());
            }
            for (int index = wanted.size(); index < slots.length; index++) {
                operation.removeParameter(slots[index]);
            }
            JsonArray after = new JsonArray();
            com.vp.plugin.model.IParameter[] applied = operation.toParameterArray();
            if (applied != null) {
                for (com.vp.plugin.model.IParameter parameter : applied) {
                    after.add(parameterSnapshot(parameter));
                }
            }
            entry.add("parameters", after);
        }
    }

    private static JsonObject parameterSnapshot(com.vp.plugin.model.IParameter parameter) {
        JsonObject json = new JsonObject();
        json.addProperty("name", parameter.getName());
        json.addProperty("type", parameter.getTypeAsString());
        json.addProperty("direction", parameter.getDirection());
        return json;
    }

    private static void applyParameterFields(com.vp.plugin.model.IParameter parameter,
            JsonObject want) {
        JsonElement name = want.get("name");
        if (name != null && !name.isJsonNull()) {
            parameter.setName(name.getAsString().trim());
        }
        JsonElement type = want.get("type");
        if (type != null && !type.isJsonNull()) {
            parameter.setType(type.getAsString());
        }
        JsonElement direction = want.get("direction");
        if (direction != null && !direction.isJsonNull()) {
            parameter.setDirection(direction.getAsString());
        }
    }

    private static void applyColumn(com.vp.plugin.model.IDBColumn column, JsonObject op,
            JsonObject entry, JsonObject snapshot) {
        JsonElement type = op.get("type");
        if (type != null && !type.isJsonNull()) {
            snapshot.addProperty("type", column.getTypeName());
            String name = type.getAsString();
            int length = op.has("length") && !op.get("length").isJsonNull()
                    ? op.get("length").getAsInt() : column.getLength();
            // setTypeName alone leaves the type code at integer, so the ERD
            // renders integer(255); the typed setter updates code and name.
            if (!column.setType(name, length, column.getScale())) {
                column.setTypeName(name);
            }
            entry.addProperty("type", column.getTypeName());
        }
        JsonElement length = op.get("length");
        if (length != null && !length.isJsonNull()) {
            snapshot.addProperty("length", column.getLength());
            column.setLength(length.getAsInt());
            entry.addProperty("length", column.getLength());
        }
        JsonElement nullable = op.get("nullable");
        if (nullable != null && !nullable.isJsonNull()) {
            snapshot.addProperty("nullable", column.isNullable());
            column.setNullable(nullable.getAsBoolean());
            entry.addProperty("nullable", column.isNullable());
        }
        JsonElement primaryKey = op.get("primary_key");
        if (primaryKey != null && !primaryKey.isJsonNull()) {
            snapshot.addProperty("primary_key", column.isPrimaryKey());
            column.setPrimaryKey(primaryKey.getAsBoolean());
            entry.addProperty("primary_key", column.isPrimaryKey());
        }
        JsonElement unique = op.get("unique");
        if (unique != null && !unique.isJsonNull()) {
            snapshot.addProperty("unique", column.isUnique());
            column.setUnique(unique.getAsBoolean());
            entry.addProperty("unique", column.isUnique());
        }
    }

    /** Best-effort restore of every snapshotted member field, in reverse. */
    private static void restoreMember(IModelElement member, JsonObject snapshot) {
        if (snapshot.has("name")) {
            member.setName(snapshot.get("name").getAsString());
        }
        if (member instanceof com.vp.plugin.model.IAttribute) {
            com.vp.plugin.model.IAttribute attribute = (com.vp.plugin.model.IAttribute) member;
            if (snapshot.has("type")) {
                attribute.setType(snapshot.get("type").getAsString());
            }
            if (snapshot.has("visibility")) {
                attribute.setVisibility(snapshot.get("visibility").getAsString());
            }
            if (snapshot.has("multiplicity")) {
                attribute.setMultiplicity(snapshot.get("multiplicity").getAsString());
            }
            if (snapshot.has("initial_value")) {
                attribute.setInitialValue(snapshot.get("initial_value").getAsString());
            }
        } else if (member instanceof com.vp.plugin.model.IOperation) {
            com.vp.plugin.model.IOperation operation =
                    (com.vp.plugin.model.IOperation) member;
            if (snapshot.has("return_type")) {
                operation.setReturnType(snapshot.get("return_type").getAsString());
            }
            if (snapshot.has("visibility")) {
                operation.setVisibility(snapshot.get("visibility").getAsString());
            }
            if (snapshot.has("parameters")) {
                restoreParameters(operation, snapshot.getAsJsonArray("parameters"));
            }
        } else if (member instanceof com.vp.plugin.model.IDBColumn) {
            com.vp.plugin.model.IDBColumn column = (com.vp.plugin.model.IDBColumn) member;
            if (snapshot.has("type")) {
                column.setTypeName(snapshot.get("type").getAsString());
            }
            if (snapshot.has("length")) {
                column.setLength(snapshot.get("length").getAsInt());
            }
            if (snapshot.has("nullable")) {
                column.setNullable(snapshot.get("nullable").getAsBoolean());
            }
            if (snapshot.has("primary_key")) {
                column.setPrimaryKey(snapshot.get("primary_key").getAsBoolean());
            }
            if (snapshot.has("unique")) {
                column.setUnique(snapshot.get("unique").getAsBoolean());
            }
        }
    }

    private static void restoreParameters(com.vp.plugin.model.IOperation operation,
            JsonArray snapshot) {
        com.vp.plugin.model.IParameter[] current = operation.toParameterArray();
        int currentCount = current == null ? 0 : current.length;
        for (int index = 0; index < snapshot.size(); index++) {
            JsonObject want = snapshot.get(index).getAsJsonObject();
            com.vp.plugin.model.IParameter parameter;
            if (index < currentCount) {
                parameter = current[index];
            } else {
                parameter = operation.createParameter();
            }
            applyParameterFields(parameter, want);
        }
        if (current != null) {
            for (int index = snapshot.size(); index < current.length; index++) {
                operation.removeParameter(current[index]);
            }
        }
    }

    /**
     * Visual styling with an old-value snapshot: view colours, line and font.
     * Colours are hex like the reads report them ("#FF0000"); inherited
     * (null) values restore to null, best-effort. The line model's two-arg
     * setters take an undocumented boolean; false works.
     */
    private static JsonObject styleElement(State state, JsonObject op, String id,
            List<Compensation> compensations) {
        IDiagramElement element = requireEndpoint(state, op.get("element")).view;
        JsonObject entry = appliedEntry(id, "element", element.getId(), null);
        JsonObject snapshot = new JsonObject();
        compensations.add(new Compensation(id, () -> restoreStyle(element, snapshot)));

        JsonElement background = op.get("background");
        if (background != null && !background.isJsonNull()) {
            java.awt.Color before = element.getBackground();
            snapshot.add("background", colorToJson(before));
            element.setBackground(color(background.getAsString()));
            entry.addProperty("background", hexOrNull(element.getBackground()));
        }
        JsonElement foreground = op.get("foreground");
        if (foreground != null && !foreground.isJsonNull()) {
            snapshot.add("foreground", colorToJson(element.getForeground()));
            element.setForeground(color(foreground.getAsString()));
            entry.addProperty("foreground", hexOrNull(element.getForeground()));
        }
        JsonElement showTags = op.get("show_tags");
        if (showTags != null && !showTags.isJsonNull()) {
            if (!(element instanceof com.vp.plugin.diagram.shape.IRequirementUIModel)) {
                throw new IllegalStateException("\"show_tags\" applies to requirement boxes only.");
            }
            com.vp.plugin.diagram.shape.IRequirementUIModel box =
                    (com.vp.plugin.diagram.shape.IRequirementUIModel) element;
            int before = box.getShowAttributes();
            compensations.add(new Compensation(id, () -> box.setShowAttributes(before)));
            box.setShowAttributes(PlanValidator.SHOW_TAGS.get(showTags.getAsString()));
            for (Map.Entry<String, Integer> option : PlanValidator.SHOW_TAGS.entrySet()) {
                if (option.getValue() == box.getShowAttributes()) {
                    entry.addProperty("show_tags", option.getKey());
                }
            }
        }
        styleLabel(element, op, id, entry, compensations);
        JsonElement fillColor = op.get("fill_color");
        if (fillColor != null && !fillColor.isJsonNull()
                && element instanceof IShapeUIModel) {
            com.vp.plugin.diagram.format.IShapeUIModelFillColor fill =
                    ((IShapeUIModel) element).getFillColor();
            if (fill != null) {
                snapshot.add("fill_color", colorToJson(fill.getColor1()));
                setFillColor(fill, color(fillColor.getAsString()));
                entry.addProperty("fill_color", hexOrNull(fill.getColor1()));
            }
        }
        com.vp.plugin.diagram.format.IDiagramElementLineModel line = element.getLineModel();
        if (line != null) {
            JsonElement lineColor = op.get("line_color");
            if (lineColor != null && !lineColor.isJsonNull()) {
                snapshot.add("line_color", colorToJson(line.getColor()));
                line.setColor(color(lineColor.getAsString()), false);
                entry.addProperty("line_color", hexOrNull(line.getColor()));
            }
            JsonElement lineWeight = op.get("line_weight");
            if (lineWeight != null && !lineWeight.isJsonNull()) {
                snapshot.addProperty("line_weight", line.getWeight());
                line.setWeight(lineWeight.getAsFloat(), false);
                entry.addProperty("line_weight", line.getWeight());
            }
        }
        com.vp.plugin.diagram.format.IElementFont font = element.getElementFont();
        if (font != null) {
            JsonElement fontColor = op.get("font_color");
            if (fontColor != null && !fontColor.isJsonNull()) {
                snapshot.add("font_color", colorToJson(font.getColor()));
                font.setColor(color(fontColor.getAsString()));
                entry.addProperty("font_color", hexOrNull(font.getColor()));
            }
            JsonElement fontSize = op.get("font_size");
            if (fontSize != null && !fontSize.isJsonNull()) {
                snapshot.addProperty("font_size", font.getSize());
                font.setSize(fontSize.getAsInt());
                entry.addProperty("font_size", font.getSize());
            }
            JsonElement fontName = op.get("font_name");
            if (fontName != null && !fontName.isJsonNull()) {
                snapshot.addProperty("font_name", font.getName());
                font.setName(fontName.getAsString().trim());
                entry.addProperty("font_name", font.getName());
            }
            JsonElement fontBold = op.get("font_bold");
            if (fontBold != null && !fontBold.isJsonNull()) {
                snapshot.addProperty("font_bold", font.isBold());
                font.setBold(fontBold.getAsBoolean());
                entry.addProperty("font_bold", font.isBold());
            }
            JsonElement fontItalic = op.get("font_italic");
            if (fontItalic != null && !fontItalic.isJsonNull()) {
                snapshot.addProperty("font_italic", font.isItalic());
                font.setItalic(fontItalic.getAsBoolean());
                entry.addProperty("font_italic", font.isItalic());
            }
        }
        VpLog.info("APPLY style_element id=" + id + " view=" + element.getId());
        return entry;
    }

    /**
     * style_element's label_visible / label_position (issue #4): the shape's
     * caption is shown or hidden, or its box moved beside the shape. The
     * previous visibility and box are restored on compensation and revert.
     */
    private static void styleLabel(IDiagramElement element, JsonObject op, String id, JsonObject entry,
            List<Compensation> compensations) {
        JsonElement visible = op.get("label_visible");
        JsonElement position = op.get("label_position");
        boolean wantVisible = visible != null && !visible.isJsonNull();
        boolean wantPosition = position != null && !position.isJsonNull();
        if (!wantVisible && !wantPosition) {
            return;
        }
        ICaptionUIModel caption = element.getCaptionUIModel();
        if (caption == null) {
            throw new IllegalStateException("This element has no label to style.");
        }
        boolean wasVisible = caption.isVisible();
        int oldSide = caption.getSide();
        int[] old = {caption.getX(), caption.getY(), caption.getWidth(), caption.getHeight()};
        compensations.add(new Compensation(id, () -> {
            caption.setSide(oldSide);
            caption.setBounds(old[0], old[1], old[2], old[3]);
            caption.setVisible(wasVisible);
        }));
        if (wantPosition) {
            int[] box;
            caption.setSide(position.isJsonObject() ? ICaptionUIModel.SIDE_FREEMOVE
                    : LABEL_SIDE_CODES.get(position.getAsString()));
            if (position.isJsonObject()) {
                JsonObject wanted = position.getAsJsonObject();
                box = new int[] {wanted.get("x").getAsInt(), wanted.get("y").getAsInt(),
                        number(wanted, "width", Math.max(old[2], 1)), number(wanted, "height", Math.max(old[3], 1))};
            } else {
                com.vp.plugin.diagram.format.IElementFont font = element.getElementFont();
                String family = font == null || font.getName() == null ? "Dialog" : font.getName();
                int size = font == null || font.getSize() <= 0 ? 11 : font.getSize();
                IModelElement model = element.getModelElement();
                int textWidth = vpmcp.layout.TextMeasure.awt(family, size)
                        .width(model == null ? "" : model.getName());
                box = labelBoxFor(position.getAsString(), element.getX(), element.getY(),
                        element.getWidth(), element.getHeight(), textWidth, size + 5);
            }
            caption.setBounds(box[0], box[1], box[2], box[3]);
        }
        if (wantVisible) {
            caption.setVisible(visible.getAsBoolean());
        }
        entry.addProperty("label_visible", caption.isVisible());
        JsonObject label = new JsonObject();
        label.addProperty("x", caption.getX());
        label.addProperty("y", caption.getY());
        label.addProperty("width", caption.getWidth());
        label.addProperty("height", caption.getHeight());
        entry.add("label", label);
    }

    /** VP's caption side for each label_position word. */
    private static final Map<String, Integer> LABEL_SIDE_CODES = Map.of(
            "inside", ICaptionUIModel.SIDE_CENTER, "above", ICaptionUIModel.SIDE_NORTH,
            "below", ICaptionUIModel.SIDE_SOUTH, "left", ICaptionUIModel.SIDE_WEST,
            "right", ICaptionUIModel.SIDE_EAST);

    /**
     * A label box beside or inside a shape: the text's width plus padding,
     * one line high, centred on the shape's middle along the other axis.
     * Pure geometry. Sides: inside, above, below, left, right.
     */
    public static int[] labelBoxFor(String side, int x, int y, int width, int height, int textWidth,
            int lineHeight) {
        int boxWidth = Math.max(textWidth + 8, 16);
        int boxHeight = Math.max(lineHeight, 1);
        int centerX = x + width / 2;
        int centerY = y + height / 2;
        int gap = 4;
        switch (side) {
            case "above":
                return new int[] {centerX - boxWidth / 2, y - boxHeight - gap, boxWidth, boxHeight};
            case "below":
                return new int[] {centerX - boxWidth / 2, y + height + gap, boxWidth, boxHeight};
            case "left":
                return new int[] {x - boxWidth - gap, centerY - boxHeight / 2, boxWidth, boxHeight};
            case "right":
                return new int[] {x + width + gap, centerY - boxHeight / 2, boxWidth, boxHeight};
            case "inside":
                return new int[] {centerX - boxWidth / 2, centerY - boxHeight / 2, boxWidth, boxHeight};
            default:
                throw new IllegalArgumentException("Unknown label side \"" + side + "\".");
        }
    }

    /**
     * The escape hatch: one no-arg create method of IModelElementFactory,
     * invoked reflectively. A diagram is optional — without one the result
     * is an orphan model (listable via vp_list_models); with one, placement
     * is attempted and a failure to place is reported, not hidden.
     * vp_id is the model id; view_id is added when a view was placed.
     */
    private static JsonObject createRaw(State state, JsonObject op, String id,
            List<Compensation> compensations) {
        String method = op.get("factory_method").getAsString().trim();
        IModelElement model;
        try {
            model = (IModelElement) state.factory.getClass()
                    .getMethod(method).invoke(state.factory);
        } catch (NoSuchMethodException missing) {
            throw new IllegalStateException("Op \"" + id + "\": the factory has no method \""
                    + method + "\"; see vp://schemas factory-creates for the known set.");
        } catch (Exception failure) {
            throw new IllegalStateException("Op \"" + id + "\": factory method \"" + method
                    + "\" failed: " + failure);
        }
        if (model == null) {
            throw new IllegalStateException("Op \"" + id + "\": factory method \"" + method
                    + "\" returned nothing.");
        }

        String name = null;
        if (op.get("name") != null && !op.get("name").isJsonNull()) {
            name = op.get("name").getAsString().trim();
            model.setName(name);
        }
        String effectiveName = model.getName();

        IDiagramElement view = null;
        IDiagramUIModel diagram = null;
        if (op.get("diagram") != null && !op.get("diagram").isJsonNull()) {
            diagram = requireDiagram(state, op.get("diagram"));
            view = state.diagrams.createDiagramElement(diagram, model);
            if (view != null) {
                view.setBounds(number(op, "x", 10), number(op, "y", 10),
                        number(op, "width", 80), number(op, "height", 40));
            }
        }

        final IModelElement created = model;
        final IDiagramElement placed = view;
        final IDiagramUIModel owner = diagram;
        compensations.add(new Compensation(id, () -> {
            if (placed != null) {
                deleteView(owner, placed, created);
            } else {
                created.delete();
            }
        }));
        state.models.put(id, model);
        if (view != null) {
            state.views.put(id, view);
            state.owners.put(view.getId(), diagram);
        }

        VpLog.info("APPLY create_raw id=" + id + " method=" + method
                + " model=" + model.getId() + " placed=" + (view != null));
        JsonObject entry = appliedEntry(id, view == null ? "model" : "element",
                model.getId(), effectiveName);
        entry.addProperty("method", method);
        entry.addProperty("placed", view != null);
        if (view != null) {
            entry.addProperty("view_id", view.getId());
        } else if (diagram != null) {
            entry.addProperty("note", "no view could be placed on this diagram kind; "
                    + "some model kinds are transient in VP (not saved, not listed)");
        } else {
            entry.addProperty("note", "orphan model; show it with show_element if it is "
                    + "not one of VP's transient kinds");
        }
        if (name != null && !name.equals(effectiveName)) {
            entry.addProperty("name_warning",
                    "VP kept \"" + effectiveName + "\" instead of \"" + name + "\".");
        }
        return entry;
    }

    private static java.awt.Color color(String hex) {
        String normalized = hex.startsWith("#") ? hex : "#" + hex;
        return java.awt.Color.decode(normalized);
    }

    /**
     * Shape-fill write with an explicit flush. The color setters stage the
     * value (readable immediately) but the renderer only picks it up after
     * applySetting() — and only when the setter's boolean is true (false
     * stages silently). The line
     * model's setters need no flush, which is why line/font styling always
     * worked. Package-visible for unit tests.
     */
    static void setFillColor(
            com.vp.plugin.diagram.format.IShapeUIModelFillColor fill, java.awt.Color color) {
        fill.setColor1(color, true);
        try {
            fill.applySetting();
        } catch (RuntimeException flush) {
            VpLog.info("FILL apply skipped: " + flush);
        }
    }

    private static String hexOrNull(java.awt.Color color) {
        return color == null ? null : vpmcp.vp.ColorFormat.toHex(color);
    }

    private static JsonElement colorToJson(java.awt.Color color) {
        if (color == null) {
            return com.google.gson.JsonNull.INSTANCE;
        }
        return new com.google.gson.JsonPrimitive(vpmcp.vp.ColorFormat.toHex(color));
    }

    private static void restoreStyle(IDiagramElement element, JsonObject snapshot) {
        try {
            if (snapshot.has("background")) {
                element.setBackground(restoreColor(snapshot.get("background")));
            }
            if (snapshot.has("foreground")) {
                element.setForeground(restoreColor(snapshot.get("foreground")));
            }
            if (snapshot.has("fill_color") && element instanceof IShapeUIModel) {
                com.vp.plugin.diagram.format.IShapeUIModelFillColor fill =
                        ((IShapeUIModel) element).getFillColor();
                if (fill != null) {
                    setFillColor(fill, restoreColor(snapshot.get("fill_color")));
                }
            }
            com.vp.plugin.diagram.format.IDiagramElementLineModel line = element.getLineModel();
            if (line != null) {
                if (snapshot.has("line_color")) {
                    line.setColor(restoreColor(snapshot.get("line_color")), false);
                }
                if (snapshot.has("line_weight")) {
                    line.setWeight(snapshot.get("line_weight").getAsFloat(), false);
                }
            }
            com.vp.plugin.diagram.format.IElementFont font = element.getElementFont();
            if (font != null) {
                if (snapshot.has("font_color")) {
                    font.setColor(restoreColor(snapshot.get("font_color")));
                }
                if (snapshot.has("font_size")) {
                    font.setSize(snapshot.get("font_size").getAsInt());
                }
                if (snapshot.has("font_name")) {
                    font.setName(snapshot.get("font_name").getAsString());
                }
                if (snapshot.has("font_bold")) {
                    font.setBold(snapshot.get("font_bold").getAsBoolean());
                }
                if (snapshot.has("font_italic")) {
                    font.setItalic(snapshot.get("font_italic").getAsBoolean());
                }
            }
        } catch (RuntimeException bestEffort) {
            VpLog.info("STYLE restore skipped: " + bestEffort);
        }
    }

    private static java.awt.Color restoreColor(JsonElement value) {
        return value == null || value.isJsonNull() ? null : color(value.getAsString());
    }

    private static void setMemberType(IModelElement child, JsonElement type, String id) {
        if (type == null || type.isJsonNull()) {
            return;
        }
        String want = type.getAsString();
        for (String setter : new String[] {"setType", "setTypeName"}) {
            try {
                child.getClass().getMethod(setter, String.class).invoke(child, want);
                return;
            } catch (NoSuchMethodException missing) {
                continue;
            } catch (Exception failure) {
                throw new IllegalStateException("Op \"" + id + "\" could not set type: " + failure);
            }
        }
        throw new IllegalStateException(
                "Op \"" + id + "\" wants a type, but this member kind takes none as a string.");
    }

    private static void attachMember(IModelElement parent, IModelElement child, String memberType,
            String id) {
        for (Class<?> iface : child.getClass().getInterfaces()) {
            String simple = iface.getSimpleName();
            String adder = "add" + (simple.startsWith("I") ? simple.substring(1) : simple);
            try {
                parent.getClass().getMethod(adder, iface).invoke(parent, child);
                return;
            } catch (NoSuchMethodException missing) {
                continue;
            } catch (Exception failure) {
                throw new IllegalStateException("Op \"" + id + "\" failed to attach: " + failure);
            }
        }
        throw new IllegalStateException("Op \"" + id + "\" has no adder for \"" + memberType
                + "\" on " + parent.getClass().getSimpleName() + ".");
    }

    private static void detachMember(IModelElement parent, IModelElement child, String memberType) {
        for (Class<?> iface : child.getClass().getInterfaces()) {
            String simple = iface.getSimpleName();
            String remover = "remove" + (simple.startsWith("I") ? simple.substring(1) : simple);
            try {
                parent.getClass().getMethod(remover, iface).invoke(parent, child);
                return;
            } catch (NoSuchMethodException missing) {
                continue;
            } catch (Exception failure) {
                throw new IllegalStateException("Detach failed: " + failure);
            }
        }
        throw new IllegalStateException(
                "No remover for \"" + memberType + "\"; member survives compensation.");
    }

    /**
     * View-only move. Model untouched, previous bounds restore on
     * compensation. Connectors are refused: they move via waypoints.
     */
    private static JsonObject moveElement(State state, JsonObject op, String id,
            List<Compensation> compensations) {
        Endpoint endpoint = requireEndpoint(state, op.get("element"));
        IDiagramElement view = endpoint.view;
        if (view instanceof IConnectorUIModel) {
            throw new IllegalStateException("Connectors cannot move; delete and reconnect.");
        }
        int ox = view.getX();
        int oy = view.getY();
        int ow = view.getWidth();
        int oh = view.getHeight();
        int nx = number(op, "x", ox);
        int ny = number(op, "y", oy);
        int nw = number(op, "width", ow);
        view.setBounds(nx, ny, nw, number(op, "height", oh));
        // An actor's name is drawn from absolute caption bounds that do not
        // follow the shape (live probe, ADR-0039): carry it along, keeping its
        // measured width, centred under the actor's new position.
        int[] oldCaption = null;
        if (endpoint.model != null && "Actor".equals(endpoint.model.getModelType())) {
            ICaptionUIModel caption = view.getCaptionUIModel();
            if (caption != null && caption.getWidth() > 0) {
                oldCaption = new int[] {caption.getX(), caption.getY(), caption.getWidth(), caption.getHeight()};
                int cw = caption.getWidth();
                caption.setBounds(nx + (nw - cw) / 2, ny + view.getHeight(), cw, caption.getHeight());
            }
        }
        final int[] captionBefore = oldCaption;
        compensations.add(new Compensation(id, () -> {
            view.setBounds(ox, oy, ow, oh);
            if (captionBefore != null) {
                view.getCaptionUIModel().setBounds(captionBefore[0], captionBefore[1], captionBefore[2],
                        captionBefore[3]);
            }
        }));
        reattachStraightLines(view, id, compensations);
        state.views.put(id, view);
        state.models.put(id, endpoint.model);
        VpLog.info("APPLY move_element id=" + id + " vp_id=" + view.getId());
        return appliedEntry(id, "move", view.getId(), endpoint.model.getName());
    }

    /**
     * VP keeps a line's stored end points when a shape moves, so a moved
     * actor's association ends in mid-air (live scratch run 2026-11-20). Straight
     * two-point lines attached to the moved shape are redrawn edge to edge
     * between the two shapes' borders; bent lines are left for route_connector.
     * Compensation restores the old points.
     */
    private static void reattachStraightLines(IDiagramElement view, String id, List<Compensation> compensations) {
        if (!(view instanceof IShapeUIModel)) {
            return;
        }
        java.util.Set<IConnectorUIModel> lines = new java.util.LinkedHashSet<>();
        IConnectorUIModel[] from = view.toFromConnectorArray();
        IConnectorUIModel[] to = view.toToConnectorArray();
        if (from != null) {
            lines.addAll(java.util.Arrays.asList(from));
        }
        if (to != null) {
            lines.addAll(java.util.Arrays.asList(to));
        }
        for (IConnectorUIModel line : lines) {
            java.awt.Point[] points = line.getPoints();
            IShapeUIModel a = line.getFromShape();
            IShapeUIModel b = line.getToShape();
            if (points == null || points.length != 2 || a == null || b == null || a == b) {
                continue;
            }
            int[] ra = {a.getX(), a.getY(), a.getWidth(), a.getHeight()};
            int[] rb = {b.getX(), b.getY(), b.getWidth(), b.getHeight()};
            int[] pa = vpmcp.layout.UseCaseStrategy.border(ra, isEllipse(a),
                    new int[] {rb[0] + rb[2] / 2, rb[1] + rb[3] / 2});
            int[] pb = vpmcp.layout.UseCaseStrategy.border(rb, isEllipse(b),
                    new int[] {ra[0] + ra[2] / 2, ra[1] + ra[3] / 2});
            java.awt.Point[] saved = points.clone();
            setPoints(line, new java.awt.Point[] {new java.awt.Point(pa[0], pa[1]), new java.awt.Point(pb[0], pb[1])});
            compensations.add(new Compensation(id, () -> setPoints(line, saved)));
        }
    }

    private static boolean isEllipse(IShapeUIModel shape) {
        IModelElement model = shape.getModelElement();
        return model != null && "UseCase".equals(model.getModelType());
    }

    /**
     * Fresh view of an existing model on another diagram. The model is
     * shared; compensation removes the view only.
     */
    private static JsonObject showElement(State state, JsonObject op, String id,
            List<Compensation> compensations) {
        IDiagramUIModel diagram = requireDiagram(state, op.get("diagram"));
        IModelElement model = requireModel(state, op.get("model"));
        IDiagramElement view = state.diagrams.createDiagramElement(diagram, model);
        if (view == null) {
            throw new IllegalStateException("This model cannot be shown on this diagram.");
        }
        compensations.add(new Compensation(id, () -> removeViewOnly(diagram, view)));
        if (op.has("x") || op.has("y") || op.has("width") || op.has("height")) {
            view.setBounds(number(op, "x", view.getX()), number(op, "y", view.getY()),
                    number(op, "width", view.getWidth()), number(op, "height", view.getHeight()));
        }
        JsonElement containerRef = op.get("container");
        String containerViewId = null;
        if (containerRef != null && !containerRef.isJsonNull()) {
            // View-only: the model is shared with other diagrams and keeps its owner
            // (a use case stays in its System even when framed elsewhere).
            Endpoint container = requireEndpoint(state, containerRef);
            if (!(view instanceof IShapeUIModel)) {
                throw new IllegalStateException("Only shapes can go inside a container.");
            }
            int[] keep = {view.getX(), view.getY(), view.getWidth(), view.getHeight()};
            IShapeUIModel shape = (IShapeUIModel) view;
            if (!container.view.addChild(shape)) {
                IDiagramElement parent = shape.getParent();
                if (parent == null || !container.view.getId().equals(parent.getId())) {
                    throw new IllegalStateException("VP refused to place the view inside container '"
                            + container.view.getId() + "'.");
                }
            }
            shape.setBounds(keep[0], keep[1], keep[2], keep[3]);
            containerViewId = container.view.getId();
        }
        state.views.put(id, view);
        state.models.put(id, model);
        state.owners.put(view.getId(), diagram);
        VpLog.info("APPLY show_element id=" + id + " vp_id=" + view.getId());
        JsonObject entry = appliedEntry(id, "element", model.getId(), model.getName());
        entry.addProperty("view_id", view.getId());
        if (containerViewId != null) {
            entry.addProperty("container_view_id", containerViewId);
        }
        return entry;
    }

    private static void removeViewOnly(IDiagramUIModel owner, IDiagramElement view) {
        if (owner != null) {
            owner.removeDiagramElement(view);
        }
    }

    /**
     * Model deletion: every view across every diagram goes first, then the
     * model. Final like other deletions; reports how many views went.
     */
    private static JsonObject deleteModel(State state, JsonObject op, String id) {
        IModelElement model = requireModel(state, op.get("model"));
        String modelId = model.getId();
        String name = model.getName();
        int removed = 0;
        IDiagramUIModel[] diagrams = state.project.toDiagramArray();
        if (diagrams != null) {
            for (IDiagramUIModel diagram : diagrams) {
                if (diagram == null || diagram.toDiagramElementArray() == null) {
                    continue;
                }
                for (IDiagramElement view : diagram.toDiagramElementArray()) {
                    if (view != null && view.getModelElement() != null
                            && modelId.equals(view.getModelElement().getId())) {
                        diagram.removeDiagramElement(view);
                        removed++;
                    }
                }
            }
        }
        model.delete();
        VpLog.info("APPLY delete_model id=" + id + " model=" + modelId + " views=" + removed);
        JsonObject entry = appliedEntry(id, "deletion", modelId, name);
        entry.addProperty("views_removed", removed);
        return entry;
    }

    private static IModelElement requireModel(State state, JsonElement reference) {
        if (reference != null) {
            if (reference.isJsonObject()) {
                IModelElement planned = state.models.get(reference.getAsJsonObject().get("ref")
                        .getAsString());
                if (planned != null) {
                    return planned;
                }
            } else if (reference.isJsonPrimitive()) {
                IModelElement found = vpmcp.vp.ModelLookup.byId(state.project,
                        reference.getAsString());
                if (found != null) {
                    return found;
                }
            }
        }
        throw new IllegalStateException("Model reference no longer resolves; re-run preview.");
    }

    /**
     * Re-files a model element (with its children) or a diagram under another
     * owner, as a drag in VP's Model Explorer does. The move is read back and
     * refused when VP kept the old owner; compensation moves it back, to the
     * project root when that is where it came from.
     */
    private static JsonObject moveModel(State state, JsonObject op, String id,
            List<Compensation> compensations) {
        IModelElement parent = requireModel(state, op.get("parent"));
        JsonElement diagramRef = op.get("diagram");
        if (diagramRef != null && !diagramRef.isJsonNull()) {
            IDiagramUIModel diagram = requireDiagram(state, diagramRef);
            IModelElement before = diagram.getParentModel();
            parent.addSubDiagram(diagram);
            compensations.add(new Compensation(id, () -> {
                if (before != null) {
                    before.addSubDiagram(diagram);
                } else {
                    diagramToRoot(state.project, diagram);
                }
            }));
            IModelElement now = diagram.getParentModel();
            if (now == null || !parent.getId().equals(now.getId())) {
                throw new IllegalStateException("VP kept diagram '" + diagram.getName() + "' under "
                        + ownerName(now) + " instead of '" + parent.getName() + "'.");
            }
            VpLog.info("APPLY move_model id=" + id + " diagram=" + diagram.getId() + " to=" + parent.getId());
            JsonObject entry = appliedEntry(id, "move", diagram.getId(), diagram.getName());
            entry.addProperty("from", ownerName(before));
            entry.addProperty("to", parent.getName());
            return entry;
        }
        IModelElement model = requireModel(state, op.get("model"));
        IModelElement before = model.getParent();
        parent.addChild(model);
        compensations.add(new Compensation(id, () -> {
            if (before != null) {
                before.addChild(model);
            } else {
                moveToRoot(state.project, model);
            }
        }));
        IModelElement now = model.getParent();
        if (now == null || !parent.getId().equals(now.getId())) {
            throw new IllegalStateException("VP kept '" + model.getName() + "' under " + ownerName(now)
                    + " instead of '" + parent.getName() + "' (it may not allow a " + model.getModelType()
                    + " inside a " + parent.getModelType() + ").");
        }
        VpLog.info("APPLY move_model id=" + id + " model=" + model.getId() + " to=" + parent.getId());
        JsonObject entry = appliedEntry(id, "move", model.getId(), model.getName());
        entry.addProperty("from", ownerName(before));
        entry.addProperty("to", parent.getName());
        entry.addProperty("children", model.childCount());
        return entry;
    }

    private static String ownerName(IModelElement owner) {
        return owner == null ? "the project root" : "'" + owner.getName() + "'";
    }

    /** A diagram back to the project root: detach it from its owner and check it stayed. */
    static void diagramToRoot(IProject project, IDiagramUIModel diagram) {
        IModelElement owner = diagram.getParentModel();
        if (owner != null) {
            owner.removeSubDiagram(diagram);
        }
        boolean kept = false;
        IDiagramUIModel[] all = project.toDiagramArray();
        for (IDiagramUIModel other : all == null ? new IDiagramUIModel[0] : all) {
            kept |= other != null && diagram.getId().equals(other.getId());
        }
        if (diagram.getParentModel() != null || !kept) {
            throw new IllegalStateException("Could not move diagram '" + diagram.getName()
                    + "' back to the project root; drag it there in the Model Explorer.");
        }
    }

    /**
     * Back to the project root, which has no addChild: detach from the
     * current owner and check that VP kept the element as a root model.
     */
    static void moveToRoot(IProject project, IModelElement model) {
        IModelElement owner = model.getParent();
        if (owner != null) {
            owner.removeChild(model);
        }
        if (model.getParent() != null || project.getModelElementById(model.getId()) == null) {
            throw new IllegalStateException("Could not move '" + model.getName()
                    + "' back to the project root; drag it there in the Model Explorer.");
        }
    }

    private static JsonObject deleteDiagram(State state, JsonObject op, String id) {
        IDiagramUIModel diagram = requireDiagram(state, op.get("diagram"));
        String vpId = diagram.getId();
        String name = diagram.getName();
        diagram.delete();
        VpLog.info("APPLY delete_diagram id=" + id + " vp_id=" + vpId);
        return appliedEntry(id, "deletion", vpId, name);
    }

    private static JsonObject deleteElement(State state, JsonObject op, String id) {
        Endpoint endpoint = requireEndpoint(state, op.get("element"));
        IDiagramUIModel owner = findOwner(state, endpoint.view.getId());
        String vpId = endpoint.view.getId();
        deleteView(owner, endpoint.view, endpoint.model);
        VpLog.info("APPLY delete_element id=" + id + " vp_id=" + vpId);
        return appliedEntry(id, "deletion", vpId, endpoint.model.getName());
    }

    private static void deleteView(IDiagramUIModel owner, IDiagramElement view, IModelElement model) {
        RuntimeException first = null;
        try {
            if (owner != null) {
                owner.removeDiagramElement(view);
            }
        } catch (RuntimeException failure) {
            first = failure;
        }
        try {
            if (model != null) {
                model.delete();
            }
        } catch (RuntimeException failure) {
            if (first != null) {
                throw first;
            }
            throw failure;
        }
        if (first != null) {
            throw first;
        }
    }

    private static IDiagramUIModel findOwner(State state, String viewId) {
        IDiagramUIModel planned = state.owners.get(viewId);
        if (planned != null) {
            return planned;
        }
        IDiagramUIModel[] diagrams = state.project.toDiagramArray();
        if (diagrams != null) {
            for (IDiagramUIModel diagram : diagrams) {
                if (diagram == null) {
                    continue;
                }
                IDiagramElement[] elements = diagram.toDiagramElementArray();
                if (elements == null) {
                    continue;
                }
                for (IDiagramElement element : elements) {
                    if (element != null && viewId.equals(element.getId())) {
                        return diagram;
                    }
                }
            }
        }
        return null;
    }

    private static void pinMember(IDiagramElement connector, JsonElement member, boolean from) {
        if (member == null || member.isJsonNull() || !(connector instanceof IConnectorUIModel)) {
            return;
        }
        IConnectorUIModel link = (IConnectorUIModel) connector;
        if (from) {
            link.setFromMemberId(member.getAsString());
        } else {
            link.setToMemberId(member.getAsString());
        }
    }

    /** Caption box under an actor shape; pure geometry, no VP. */
    public static int[] actorCaptionBounds(int x, int y, int width, int height) {
        return new int[] {x + (width - 50) / 2, y + height, 50, 15};
    }

    /** Caption box centered inside a state/decision shape; pure geometry, no VP. */
    public static int[] insideCaptionBounds(int x, int y, int width, int height) {
        return new int[] {x + width / 2 - 40, y + height / 2 - 8, 80, 16};
    }

    /**
     * Types whose fresh views draw no name until the name changes after the
     * view exists (issue #1, live 2026-11-23: actions and System boundaries
     * stayed blank in VP's own canvas with a sized, visible caption; a
     * same-name rename did nothing, a rename away and back drew them).
     */
    private static final java.util.Set<String> NAME_REDRAW_TYPES =
            java.util.Set.of("ActivityAction", "ActivityPartition", "System");

    /**
     * Renames away and back so VP draws the caption. Leaves the model alone
     * when VP did not keep the wanted name in the first place (that case is
     * reported as name_warning), and re-asserts it if the round trip slipped.
     */
    static void redrawName(IModelElement model, String name) {
        if (name.isEmpty() || !name.equals(model.getName())) {
            return;
        }
        model.setName(name + " ~");
        model.setName(name);
        if (!name.equals(model.getName())) {
            model.setName(name);
        }
    }

    /**
     * An unnamed control node (issue #2): when VP filled in a default name,
     * its label is hidden so the node draws unlabeled. Returns a note for
     * the applied entry, or null when there was nothing to hide.
     */
    static String hideDefaultName(IDiagramElement view, IModelElement model) {
        String kept = model.getName();
        if (PlanValidator.isBlankName(kept)) {
            return null;
        }
        ICaptionUIModel caption = view.getCaptionUIModel();
        if (caption == null) {
            return "VP named it \"" + kept + "\" and it has no label to hide.";
        }
        caption.setVisible(false);
        return caption.isVisible() ? "VP named it \"" + kept + "\" and kept the label visible."
                : "VP named it \"" + kept + "\"; the label is hidden.";
    }

    /** Types whose fresh views get a zero-area caption only sometimes (issue #1). */
    private static final java.util.Set<String> ZERO_CAPTION_TYPES =
            java.util.Set.of("ActivityAction", "ActivityPartition");

    /**
     * The caption box a freshly placed shape needs so VP draws its name, or
     * null to keep VP's own. VP gives some fresh shapes a 0x0 caption and then
     * draws no name until a rename (ADR-0015 for actors, states and decisions;
     * issue #1 for actions and lanes). Actors, states and decisions always get
     * the box; actions and lanes only when VP left theirs empty. Pure geometry.
     */
    public static int[] freshCaptionBounds(String modelType, int x, int y, int width, int height,
            int captionWidth, int captionHeight) {
        if ("Actor".equals(modelType)) {
            return actorCaptionBounds(x, y, width, height);
        }
        if ("State2".equals(modelType) || "DecisionNode".equals(modelType)) {
            return insideCaptionBounds(x, y, width, height);
        }
        if (!ZERO_CAPTION_TYPES.contains(modelType) || (captionWidth > 0 && captionHeight > 0)) {
            return null;
        }
        int inner = Math.max(1, width - 8);
        if ("ActivityPartition".equals(modelType)) {
            // A lane's name sits in its header band along the top edge.
            return new int[] {x + 4, y + 2, inner, 18};
        }
        return new int[] {x + 4, y + Math.max(0, (height - 16) / 2), inner, 16};
    }

    /** True when two connector paths have the same points in the same order. */
    public static boolean samePath(java.awt.Point[] actual, java.awt.Point[] wanted) {
        int a = actual == null ? 0 : actual.length;
        int b = wanted == null ? 0 : wanted.length;
        if (a != b) {
            return false;
        }
        for (int i = 0; i < a; i++) {
            if (actual[i] == null || !actual[i].equals(wanted[i])) {
                return false;
            }
        }
        return true;
    }

    /**
     * Puts a requested path on a fresh connector when VP's createConnector
     * built a different one (issue #3: bends ignored, while the same points
     * via route_connector stick). Returns true when the path had to be set.
     */
    static boolean enforcePath(IConnectorUIModel connector, java.awt.Point[] wanted) {
        if (wanted == null || wanted.length < 2 || samePath(connector.getPoints(), wanted)) {
            return false;
        }
        setPoints(connector, wanted);
        return true;
    }

    /** View-first shapes for types that refuse model-first placement. */
    private static final Map<String, String> VIEW_FIRST_SHAPES = Map.of("LifeLine", "InteractionLifeLine");

    private static IModelElement newElement(IModelElementFactory factory, String modelType) {
        try {
            return (IModelElement) factory.getClass().getMethod("create" + modelType).invoke(factory);
        } catch (Exception failure) {
            throw new IllegalStateException(
                    "Unvalidated model_type \"" + modelType + "\": " + failure);
        }
    }

    private static IModelElement newRelationship(IModelElementFactory factory, String relType) {
        try {
            return (IModelElement) factory.getClass().getMethod("create" + relType).invoke(factory);
        } catch (Exception failure) {
            throw new IllegalStateException("Unvalidated rel_type \"" + relType + "\": " + failure);
        }
    }

    private static IDiagramUIModel requireDiagram(State state, JsonElement reference) {
        if (reference != null) {
            if (reference.isJsonObject()) {
                IDiagramUIModel planned =
                        state.planDiagrams(reference.getAsJsonObject().get("ref").getAsString());
                if (planned != null) {
                    return planned;
                }
            } else if (reference.isJsonPrimitive()) {
                IDiagramUIModel[] diagrams = state.project.toDiagramArray();
                if (diagrams != null) {
                    for (IDiagramUIModel diagram : diagrams) {
                        if (diagram != null && reference.getAsString().equals(diagram.getId())) {
                            return diagram;
                        }
                    }
                }
            }
        }
        throw new IllegalStateException("Diagram reference no longer resolves; re-run preview.");
    }

    /**
     * Replaces a connector's path (ADR-0039). Moving shapes leaves connector
     * waypoints where they were, so a tidy re-routes every line it touches.
     * Compensation restores the previous points.
     */
    private static JsonObject routeConnector(State state, JsonObject op, String id,
            List<Compensation> compensations) {
        Endpoint endpoint = requireEndpoint(state, op.get("element"));
        if (!(endpoint.view instanceof IConnectorUIModel)) {
            throw new IllegalStateException("route_connector target is not a connector.");
        }
        IConnectorUIModel connector = (IConnectorUIModel) endpoint.view;
        java.awt.Point[] before = connector.getPoints();
        java.awt.Point[] saved = before == null ? new java.awt.Point[0] : before.clone();
        setPoints(connector, toPointArray(op.get("points")));
        compensations.add(new Compensation(id, () -> setPoints(connector, saved)));
        // A connector's label is drawn from absolute caption bounds that do not
        // follow a new path (live WashWatch run: «include»/«extend» labels stayed
        // behind and sat beside the wrong lines).
        JsonElement label = op.get("label");
        ICaptionUIModel caption = connector.getCaptionUIModel();
        JsonObject labelOut = null;
        if (label != null && label.isJsonObject() && caption != null) {
            JsonObject box = label.getAsJsonObject();
            int[] old = {caption.getX(), caption.getY(), caption.getWidth(), caption.getHeight()};
            caption.setBounds(box.get("x").getAsInt(), box.get("y").getAsInt(),
                    number(box, "width", old[2]), number(box, "height", old[3]));
            compensations.add(new Compensation(id, () -> caption.setBounds(old[0], old[1], old[2], old[3])));
            labelOut = new JsonObject();
            labelOut.addProperty("x", caption.getX());
            labelOut.addProperty("y", caption.getY());
            labelOut.addProperty("width", caption.getWidth());
            labelOut.addProperty("height", caption.getHeight());
        }
        VpLog.info("APPLY route_connector id=" + id + " vp_id=" + connector.getId());
        JsonObject entry = appliedEntry(id, "route", connector.getId(),
                endpoint.model == null ? null : endpoint.model.getName());
        entry.addProperty("points", connector.getPoints() == null ? 0 : connector.getPoints().length);
        if (labelOut != null) {
            entry.add("label", labelOut);
        }
        return entry;
    }

    private static void setPoints(IConnectorUIModel connector, java.awt.Point[] points) {
        connector.clearPoints();
        for (java.awt.Point point : points) {
            connector.addPoint(new java.awt.Point(point));
        }
    }

    private static Endpoint requireEndpoint(State state, JsonElement reference) {
        if (reference != null) {
            if (reference.isJsonObject()) {
                String id = reference.getAsJsonObject().get("ref").getAsString();
                if (state.views.containsKey(id) && state.models.containsKey(id)) {
                    return new Endpoint(state.views.get(id), state.models.get(id));
                }
            } else if (reference.isJsonPrimitive()) {
                IDiagramElement view = state.project.getDiagramElementById(reference.getAsString());
                if (view != null && view.getModelElement() != null) {
                    return new Endpoint(view, view.getModelElement());
                }
            }
        }
        throw new IllegalStateException("Endpoint reference no longer resolves; re-run preview.");
    }

    private static int number(JsonObject op, String name, int fallback) {
        JsonElement value = op.get(name);
        if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            return value.getAsInt();
        }
        return fallback;
    }

    private static JsonObject appliedEntry(String id, String kind, String vpId, String name) {
        JsonObject entry = new JsonObject();
        entry.addProperty("id", id);
        entry.addProperty("kind", kind);
        entry.addProperty("vp_id", vpId);
        entry.addProperty("name", name);
        return entry;
    }

    private static JsonObject failureEntry(String id, String message) {
        JsonObject entry = new JsonObject();
        entry.addProperty("id", id);
        entry.addProperty("message", message);
        return entry;
    }

    private static JsonObject compensatedEntry(String id, boolean undone, String message) {
        JsonObject entry = new JsonObject();
        entry.addProperty("id", id);
        entry.addProperty("undone", undone);
        if (message != null) {
            entry.addProperty("message", message);
        }
        return entry;
    }

    private static JsonArray copyErrors(JsonObject validation) {
        JsonArray copy = new JsonArray();
        validation.getAsJsonArray("errors").forEach(copy::add);
        return copy;
    }

    private static JsonObject result(boolean mutated, JsonObject validation, JsonArray applied,
            JsonArray compensated, JsonArray errors) {
        JsonObject result = new JsonObject();
        result.addProperty("mutated", mutated);
        result.add("validation", validation);
        result.add("applied", applied);
        result.add("compensated", compensated);
        result.add("errors", errors);
        return result;
    }

    private static final class State {
        final IProject project;
        final DiagramManager diagrams;
        final IModelElementFactory factory;
        final Map<String, IDiagramUIModel> diagramsByPlanId = new HashMap<>();
        final Map<String, IDiagramElement> views = new HashMap<>();
        final Map<String, IModelElement> models = new HashMap<>();
        final Map<String, IDiagramUIModel> owners = new HashMap<>();

        State(IProject project, DiagramManager diagrams, IModelElementFactory factory) {
            this.project = project;
            this.diagrams = diagrams;
            this.factory = factory;
        }

        IDiagramUIModel planDiagrams(String id) {
            return diagramsByPlanId.get(id);
        }
    }

    /** One undo step: reverses a single applied op. Deletions have none. */
    public static final class Compensation {
        final String id;
        final Runnable action;

        public Compensation(String id, Runnable action) {
            this.id = id;
            this.action = action;
        }

        /** The plan op id this step reverses. */
        public String id() {
            return id;
        }

        public void run() {
            action.run();
        }
    }

    private static final class Endpoint {
        final IDiagramElement view;
        final IModelElement model;

        Endpoint(IDiagramElement view, IModelElement model) {
            this.view = view;
            this.model = model;
        }
    }
}

package vpmcp.tools;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vp.plugin.model.IProject;
import vpmcp.core.McpTool;
import vpmcp.core.McpToolException;
import vpmcp.core.ToolDefinition;
import vpmcp.vp.DiagramLocator;
import vpmcp.write.PlanValidator;
import vpmcp.write.TypeTiers;

/**
 * Dry-runs a write batch: validates every op and returns the resolved plan
 * without creating, updating, or saving anything. Nothing here mutates.
 */
public final class PreviewBatchTool implements McpTool {

    private static final String DESCRIPTION =
            "Validate a batch of diagram writes without applying anything. "
            + "Type gates are tiered: verified families behave exactly as documented; "
            + "any other type from the schema pack (see the vp://schemas resources: "
            + "diagram-types, factory-creates) is accepted but flagged \"unverified\" in "
            + "the plan — VP may veto silently or misplace, so read the result back; "
            + "types outside the pack are impossible and rejected. "
            + "Every op carries its discriminator, e.g. {\"op\": \"create_element\", ...}. "
            + "Ops: create_diagram {id, diagram_type, name}, "
            + "create_element {id, diagram, model_type, name, x, y, width, height, container?} "
            + "(name may be left out only for InitialNode, ActivityFinalNode, FlowFinalNode, MergeNode, "
            + "DecisionNode, ForkNode and JoinNode, which then draw unlabeled; names of only invisible "
            + "characters are refused) "
            + "(container is the view id or plan ref of a shape to nest inside, e.g. a System "
            + "boundary; x/y stay absolute diagram coordinates), "
            + "connect {id, diagram, rel_type, from, to, name, points?, "
            + "from_multiplicity?, to_multiplicity?, from_aggregation?, to_aggregation?, "
            + "from_navigable?, to_navigable?, identifying?} "
            + "(vp_relationship_rules lists rel_type names and the element types each joins; preview "
            + "refuses pairs VP rejects, e.g. RQTrace/Satisfy/Verify must target a Requirement; "
            + "points are absolute diagram coordinates and must span the full path "
            + "including the endpoints; intermediate-only points are straightened; "
            + "multiplicities are Unspecified/0/0..1/0..*/1/1..*/*, aggregation is "
            + "none/shared/composite on Association ends, navigability is a boolean on "
            + "Association ends, identifying is a boolean on ForeignKey; «extend» goes from the "
            + "base use case to the extending one, because VP draws the arrowhead and the extension "
            + "point at the from end; «include» goes from the including use case to the included one), "
            + "add_member {id, parent, member_type, name, type?, visibility?, multiplicity?, "
            + "initial_value?, return_type?, parameters?, length?, nullable?, primary_key?, unique?} "
            + "(parent is a view id — view_id from an applied entry — or a plan ref; "
            + "Attribute takes type/visibility/multiplicity/initial_value, Operation "
            + "return_type/visibility/parameters (full replacement), DBColumn "
            + "type/length/nullable/primary_key/unique; inapplicable fields are skipped with a note), "
            + "update_element {id, model, name?, documentation?, stereotypes?, tagged_values?, "
            + "requirement?} (requirement: {id?, text?, kind?, source?, risk?, verify_method?} on a "
            + "Requirement; id is the ID its box shows, replacing VP's REQ001 auto-number; text is the "
            + "documentation) "
            + "(stereotypes replace all; empty documentation clears it; tagged_values merges "
            + "by tag name: {\"Preconditions\": \"...\", \"Old\": null} sets or creates the named "
            + "tags, null removes one, others are untouched; values VP does not keep come back "
            + "as tagged_value_warnings), "
            + "update_member {id, member, name?, type?, visibility?, multiplicity?, "
            + "initial_value?, return_type?, parameters?, length?, nullable?, primary_key?, unique?} "
            + "(Attribute takes type/visibility/multiplicity/initial_value, Operation "
            + "return_type/visibility/parameters (full replacement), DBColumn "
            + "type/length/nullable/primary_key/unique; inapplicable fields are skipped with a note), "
            + "style_element {id, element, background?, fill_color?, foreground?, line_color?, "
            + "line_weight?, font_color?, font_size?, font_bold?, font_italic?, "
            + "font_name?, show_tags?, label_visible?, label_position?} (hex colours like \"#FF0000\", matching what "
            + "get_diagram_by_url reports; fill_color is the shape fill, "
            + "background is the element background; show_tags on a requirement box is "
            + "diagram/all/non_empty/none: which tag lines it lists, non_empty hiding blank ones; "
            + "label_visible true/false shows or hides a shape's name; label_position is "
            + "inside/above/below/left/right, or a box {x, y, width?, height?}, and moves the name's box), "
            + "create_raw {id, factory_method, diagram?, name?, x?, y?, width?, height?} "
            + "(escape hatch: any no-arg create method of IModelElementFactory, for example "
            + "\"createRequirement\"; unverified family — the result may refuse placement "
            + "on the given diagram, and a few kinds are transient in VP, never saved or "
            + "listed; see the vp://schemas factory-creates resource for the method set), "
            + "duplicate_diagram {id, diagram, name} (shallow copy: fresh views, shared models), "
            + "move_element {id, element, x?, y?, width?, height?} (straight two-point lines "
            + "attached to the moved shape are re-attached to its new edge; an actor's name follows it), "
            + "route_connector {id, element, points, label?} (replace a connector's whole path, end "
            + "points included; label {x, y, width?, height?} moves its text box too), "
            + "show_element {id, diagram, model, x?, y?, width?, height?, container?} (view of an existing "
            + "model; container puts the view inside a frame or boundary without moving the shared model), "
            + "move_model {id, model | diagram, parent} (re-file a model "
            + "element, with its children, or a diagram under another owner such as a package, like a drag in "
            + "the Model Explorer; model and parent are model ids (vp_id) or plan refs; a new package comes "
            + "from create_raw {factory_method: \"createPackage\", name} and is then a parent ref; views on "
            + "diagrams are unchanged), delete_model {id, model} (model plus all its views, final), "
            + "delete_diagram {id, diagram} (views go, models stay as orphans — "
            + "follow with delete_model), delete_element {id, element} "
            + "(removes the view and deletes its model). "
            + "Ids and diagram/endpoint slots accept plan refs as {\"ref\": \"<op id>\"}. "
            + "Applied entries report vp_id as the model id (stable identity) plus "
            + "view_id where a view exists. "
            + "Returns {valid, plan[] (each with its undo), errors[]}; valid plans are applied with apply_batch.";

    private static final String INPUT_SCHEMA =
            "{\"type\":\"object\","
            + "\"properties\":{\"ops\":{\"type\":\"array\",\"description\":\"Write ops in dependency order.\"}},"
            + "\"required\":[\"ops\"],\"additionalProperties\":false}";

    private final ToolDefinition definition = new ToolDefinition("vp_preview_batch", DESCRIPTION,
            JsonParser.parseString(INPUT_SCHEMA).getAsJsonObject());
    private final TypeTiers tiers;

    /** Verified-only tiers: the pre-pack behavior, for dev servers and tests. */
    public PreviewBatchTool() {
        this(TypeTiers.verifiedOnly());
    }

    public PreviewBatchTool(TypeTiers tiers) {
        this.tiers = tiers;
    }

    @Override
    public ToolDefinition getDefinition() {
        return definition;
    }

    @Override
    public JsonObject execute(JsonObject params) throws McpToolException {
        JsonElement ops = params.get("ops");
        if (ops == null || !ops.isJsonArray()) {
            throw new McpToolException("\"ops\" is required and must be an array.");
        }
        IProject project = DiagramLocator.requireOpenProject();
        JsonObject result = new JsonObject();
        result.addProperty("mutated", false);
        result.add("validation", PlanValidator.validate(project, ops.getAsJsonArray(), tiers));
        return result;
    }
}

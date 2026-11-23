# 0042: Shape labels (unnamed nodes, label placement, label_not_drawn)

## Context

Three issues were about whether a shape's name shows:
- #2: preview required a name on every element, so merge diamonds got a
  zero-width space as their name.
- #4: there was no way to move a shape's label or hide it.
- #11: lint did not notice names that VP never drew (see ADR-0041).

## VP facts (probed live, 2026-11-23)

- **An InitialNode or ForkNode created without a name keeps "".** A
  MergeNode gets VP's default name "MergeNode".
- **`ICaptionUIModel.setVisible(false)` hides a shape's name** and reads
  back as hidden.
- **Setting the label box together with the matching `setSide` keeps it
  there.** SOUTH plus a box under the diamond put the name of a decision
  node under the diamond.
- **An action made with `create_raw` has a 0x0 label box and draws
  nothing.** A same-name `update_element` that renames away and back draws
  it (ADR-0041).

## Decision

1. `create_element` may leave out `name` for the control nodes that are
   usually unlabeled: InitialNode, ActivityFinalNode, FlowFinalNode,
   MergeNode, DecisionNode, ForkNode and JoinNode. Every other type still
   requires a name.
   - The plugin sets no name.
   - When VP fills in a default anyway, the label is hidden and the
     applied entry carries a `label_note`.
2. Names made only of whitespace or invisible format characters are
   refused (`PlanValidator.isBlankName`). For control nodes the error says
   to leave the name out.
3. `style_element.label_visible` shows or hides the label.
   `style_element.label_position` places it:
   - `inside`, `above`, `below`, `left` or `right` set VP's caption side
     and a box sized to the name's measured width (`labelBoxFor`);
   - a box `{x, y, width?, height?}` sets the free-move side.

   Side, box and visibility are restored on compensation and revert.
4. `update_element` with the current name on an ActivityAction,
   ActivityPartition or System renames away and back, so it redraws a
   blank label. It reports a `label_note`.
5. New lint rules:
   - `label_not_drawn` (layout, warning): a named, visibly labelled shape
     with a 0x0 label box. It suggests that same-name update, or
     `label_position` for other types. It cannot see a sized label VP
     still leaves blank (ADR-0041).
   - `invisible_name` (info): names made only of invisible characters.

   `duplicate_name` now ignores blank and invisible names.

## Tests

12 unit tests:
- validator: unnamed control nodes, refused types, invisible names, label
  fields valid and refused;
- label box geometry for each side;
- hiding VP's default name;
- lint: flagged, hidden and unnamed cases, the suggested fix, and
  duplicates against invisible names.

Live check on probe-scratch:
- unnamed initial, merge and fork nodes drew unlabeled, with the merge
  default hidden;
- one decision label moved below its diamond, and one was hidden;
- a `create_raw` action was flagged by lint, then fixed by the same-name
  update, and lint came back at a score of 100.

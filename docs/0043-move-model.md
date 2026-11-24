# 0043: move_model (re-filing elements between packages)

## Context

A model clean-up needed existing elements re-filed into numbered
packages:
- requirement packages into "2 Requirements";
- a System with its 18 use cases into "3 Use Cases";
- about 38 loose activity elements into a new "4 Activities".

No op could change a model element's owner, so every move had to be
dragged by hand in the Model Explorer.

## VP facts (probed live on probe-scratch, 2026-11-24)

- **`parent.addChild(model)` moves the element**, and its children go
  with it: a System moved with the use case it held.
- **`parent.addSubDiagram(diagram)` re-files a diagram.** `IDiagramUIModel`
  has `getParentModel()` but no setter, and `IProject` has neither
  `addChild` nor `addSubDiagram`.
- **The way back to the project root is `owner.removeChild(model)`** (and
  `removeSubDiagram` for diagrams). The element stays in the project with
  no parent. It is not deleted.
- **Diagram views do not change** when their models move.

## Decision

1. New op `move_model {id, model | diagram, parent}`. `model` and
   `parent` are model ids or plan refs.
   - A new package comes from `create_raw {factory_method:
     "createPackage", name}` and is passed as a parent ref.
2. Preview requires exactly one of `model` and `diagram`, and a known
   parent. It refuses moving an element into itself or its own subtree.
3. Apply reads the owner back and refuses the move when VP kept the old
   one, so the batch compensates. The entry reports `from`, `to` and
   `children`, and the short apply summary keeps `from` and `to`.
4. Undo moves the element back under its previous owner. For the project
   root it detaches the element and checks it still exists with no owner.
   If that check fails, the undo stops with an error instead of losing the
   element silently.

## Tests

6 unit tests on a live-like fake model tree:
- valid moves, including into a package created in the same batch;
- moves into itself or a descendant are refused, through the whole
  ancestor chain;
- exactly one thing to move and a known parent are required;
- undo to the root detaches the element, and fails loudly when VP would
  delete it.

Live probe on probe-scratch:
- a package, a System with its use case, and an activity diagram moved
  into a new package;
- the revert put all three back at the root, with the use case still
  inside its System;
- the setup batch was then reverted, which removed everything.

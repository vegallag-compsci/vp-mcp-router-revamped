# 0041: Names on fresh views, and connect paths

## Context

Two filed bugs cost a second batch each time:
- #1: actions and lanes made by `create_element` showed no name until
  renamed.
- #3: `connect` given a bent path drew a different one, while the same
  points given to `route_connector` were kept.

Live probes on `probe-scratch` (2026-11-23) settled both before the fix
was kept.

## VP facts (probed)

- **A fresh action has a sized, visible caption and still draws no name.**
  Caption `is_visible: true` and an 112x16 box centred in the shape left
  the action blank, in VP's own canvas as well as in exports. A fresh
  System boundary is blank too.
- **Setting the same name again does nothing.** `update_element` with
  the current name left the action blank.
- **Changing the name after the view exists draws it.** A rename to
  "<name> tmp" and back drew the action and the boundary. VP draws the
  name on a name change, and the name set before the view existed does
  not count.
- **A fresh lane needs only a caption box.** A header box along its top
  edge drew "Lane A" without a rename.
- **`createConnector` kept bent points in every probe.** That held for a
  four-point association between free shapes, and also into a use case
  nested in a System boundary. The original #3 batch was not reproduced.

## Decision

1. `create_element` renames ActivityAction, ActivityPartition and System
   to "<name> ~" and back once the view is placed and nested. It skips
   this when VP did not keep the wanted name (`name_warning` reports
   that), and re-asserts the name if the round trip slipped.
2. `freshCaptionBounds` replaces the Actor/State2/DecisionNode special
   cases (ADR-0015). It also gives actions and lanes a caption box, but
   only when VP left theirs at zero area.
3. `connect` and `duplicate_diagram` compare the landed path with the
   requested one and set it with `clearPoints`/`addPoint` when they
   differ (`enforcePath`). This is a guard: no probe needed it. The log
   says `path=reapplied` when it fires. `connect` reports the landed
   `points` count when `points` were given.

## Tests

13 unit tests in `FreshViewFixesTest`:
- caption boxes stay inside the shape, and lane boxes sit at the top;
- VP-sized captions and other types are left alone;
- the earlier caption fixes are kept;
- the rename goes away and back, and skips names VP refused;
- path comparison and re-application, with no writes when the path
  already matches.

Live check after install: a new lane, action and System boundary each
drew its name from one `create_element`.

# ArcCivs settlement contract

The [runtime module map and extension rules](docs/runtime-modules.md) describe
the concrete execution owners, new-profession seam and changed-world policy.

Players found one settlement, choose a curated imported building style, place
and preview a town hall site, welcome gradual pioneers, assign a hut builder, build production and housing,
recruit residents, and upgrade buildings/town hall through three levels.
The settlement survives reload/restart. Owner-managed membership grants city
management. Owners and members may remodel their structures, including construction
footprints at every phase. `arccivs.admin` also permits editing another settlement's
ordinary structure and worksite cells. Control blocks, pending deletion and exact
accepted transaction cells retain their locks; earlier event cancellations remain effective.
Unrelated players and environmental changes remain guarded.
Pillager spawning is cancelled inside the full inclusive territory of both
ordinary and autonomous villages, for every spawn reason including patrols and
raids. The territory guard is separate from building footprints and stops when
the settlement record is retired; it does not remove already-existing entities.

## Autonomous village variation

`Settlement.autonomy != null` is a separate immutable mode, created only by an
administrator. Its real owner remains the protection and chunk permission actor;
it has no personal membership index entries, so the owner can retain a personal
city. Both local and SQL stores fence owner/mode changes. SQL migration 3 keeps
autonomous deletion receipts in a separate table so older backends cannot consume
a player's personal one-time founding reserve after an autonomous deletion. Do not downgrade a backend that has
created autonomous snapshots to a version without this mode.

Both village types use `CivInventory(PHYSICAL)`, the ordinary native construction
bill and batch payments, actual tools and recipe inputs, native world-work drops,
resident meals, research and population. `autonomy` selects automatic planning,
placement and staffing; it must not select a second production or navigation engine.
New building types follow the ordinary validation and recipe rules.

The maximum profile contains 34 ordinary buildings: 16 houses, two foresters,
two quarries, three farms, two warehouses and the remaining civic/industry types.
Town hall adult limits are 5/12/24; four nursery places at the highest level
still require real beds. New founding defaults to a protected radius of 96 and
a 32-block wall half-width, enlarged only when the actual hall footprint needs
its eight-block approach margin. Runtime planning reserves the actual buildings
and one next ordinary goal rather than the maximum 34-building forecast. When
that plot no longer fits, the same finite planner tries eight-block outer
quarters up to half-width 74. Only a successful ordinary city save adopts the
new frame; its outer walls and gates are then paid and built by normal jobs.
Saved towns never shrink. Accepted parcels, captured work and paid inner walls
keep their footprints. A bounded, versioned consolidation may close a redundant
gate on the same wall only after preserving every retained through-route and
proving both approaches to its surviving entry; the old gate becomes a real
wall through ordinary captured, paid construction. Only unpaid future plots may
be revised for a larger quarter. New mines must lie outside the current outer wall, while
an older mine may remain inside a later quarter. A failed bounded extension
does not invalidate the older town or prevent a legal existing upgrade.

Caledonia fortifications use one reviewed composite recipe per paid decoration:
a source-hashed corner tower and two native-Core-rotated wall ends. Its immutable
proof identifies actual ground barriers, interior witnesses and clear three-wide
wall-walk ports. Full bounding boxes remain occupied. A forecast may reserve
these plots, but runtime wall generation requires matching ACTIVE geometry and
the captured construction digest. Functional development precedes optional
bastions; bastions precede their joining infrastructure. Legacy walls retain
their original recipe. No arbitrary decoration supplies a wall-mask exception.
The composite compiler separately proves a connected level-seven deck with
full support and two cells of headroom, admitting paired authored spruce doors
as normally openable passages. This is detached geometry, not native collision
or NPC traversal acceptance; source door states remain unchanged.

Ordinary fortification profiles progress from simple wood to mixed and stone
walls. A new ordinary min-cut entry reserves a five-by-five footprint with one
three-wide opening through the actual wall thickness. Nearby new crossings
within sixteen blocks by Manhattan distance share one entry, with the other cut cells kept as
wall. Before forecasting infrastructure, only conflicting new unpaid plot
routes may use the existing bounded connector to reach the final opening;
accepted routes and paid footprints remain fixed. Gates at least five blocks
wide use this opening; existing three-block footprints retain a one-wide wicket.
Both have solid flanking sections and grounded joins to neighbouring wall columns.
An already-paid source grants authority only to its exact authored columns;
its bounding box alone never authorizes cutting lower natural ground. A missing
one-column seam requires a separate ordinary native capture and material bill.
Nearby gate consolidation is restricted to the same continuous wall layer,
with centres at most sixteen blocks apart and at most six intervening columns.
Every retained route is checked against the solid replacement before admission;
a candidate needing an unbuilt reroute waits. Different perimeter layers and
opposite sides remain distinct. The identity exception is confined to the
proven redundant gate becoming a wall with the same durable id and footprint.

New unpaid exterior roads should continue the street through the gate's axis.
When a worksite's frontage is close to that axis, the main route targets the
frontage and a short, fully validated approach reaches the real entrance near
the worksite. The same search budget and movement/protection rules apply; a
visual preference grants no unsupported cells or new arrival credit. Existing
paid routes retain their geometry.
New gate approaches share street axes and a six-block axial planning channel
on each side of the portal. A real depot or worksite entrance in the forecourt
keeps its local approach. These are restrictions and nonnegative cost hints for
new unpaid roads; they add no standing floor, ownership or movement credit.
The existing reverse distance field includes the same off-axis step cost and
all valid approach endpoints, while direction-dependent turn cost has no lower
estimate. Search, path length and native terrain limits remain unchanged.

Producers return excess native items to their own work building, retaining tools,
food and accepted recipe inputs. Couriers collect from fixed building containers
and deliver through the shared supply allocator and inventory journal. They do
not intercept walking producers. Existing carried shipments retain their durable
identity through restart and destination recovery. Actual holders determine space;
full storage keeps the untransferred goods with their current owner.

The supply dispatcher reviews production demand every 30 seconds using the
inventory observation it already collects. It subtracts goods on hand,
carried goods and promised output before assigning a finite batch to a worker.
A forester accepts one tree, other producers take up to four work cycles.
Workers consult their assigned order directly. A delivery during a batch
affects the next allocation. Started trees, work receipts and cargo keep their
existing recovery rules. A partially observed town can replenish a small local
reserve at a known workplace while a distant store is unavailable.

`CivsAutoSupplies` is the additional Auto privilege. It considers only known
construction, accepted work/research and hungry-resident demands. It uses the
existing bounded native supply capture, subtracts local items, carried supplies,
incoming cargo and exportable goods elsewhere, then journals only the remaining
deficit into the target's real containers. Stale or unavailable observations wait
for capture; new native reads do not scan the entire town in a grant pulse.
Ordinary settlements receive no automatic grants. Auto containers permit nearby
inspection, while item modification and extraction require `arccivs.admin` and
retain deletion and accepted-receipt locks.

`CivsAutonomy.legacyStock` identifies only saved Auto records without inventory.
After accepted journals drain, `CivsAutoStorageMigration` converts their remaining
closed stock exactly once. Each FOOD unit becomes one BREAD. Shared stock goes to the warehouse (hall fallback),
producer pending goods retain their workplace, and accepted cargo retains its
destination. Unplaced migration goods are durable reserves and are not spendable.
A full local workplace never silently overflows its producer reserve into the hall.
Existing native bags, food and equipment are not converted again. Unfinished
forestry jobs keep their selected tree, cursor and harvested prefix. Historical
already-paid construction, research and replacement kits retain their saved terms.
Farm and forest invalidations use the packed X/Z column key. A tree scan
looks up soil and the crop above it in the current local field geometry.
Irrigation and former beds stay outside this check. Seed reserves still use
the number of soil entries, including duplicates, with the same fallback of
16 and the same compost requirement. No output or currency rate changes.
Once the city has a physical inventory, workers, research and construction can use
available slots while other goods wait for space. Auto top-ups account for pending
units of the requested material at the destination and at depots serving it. Mode change
invalidates worksite observations once rather than resetting their search every tick.

Meals consume carried food through the same observed animation and receipt in
both modes. Existing food in an eligible building's exact native control barrel
remains accessible during SITE and CONSTRUCTING. Other indexed holders still
require ACTIVE, as does tavern service. Native ownership, reach, slot debit and receipt validation remain
authoritative, without another food grant.

In a physical Auto village the optional `garrison-supplies` setting gives the
first active, staffed guard tower recurring supply orders. Couriers bring logs,
wheat, gravel, glass, charcoal, shovels and books to its own stores. Each kind
can be issued once per five minutes while supplied. The stock observation
nominates complete lots and the inventory journal debits the actual plain
items at the tower and records the issue together. The next load can start
travelling immediately. Missing goods, downtime and re-enabling the setting
do not accumulate additional issues. Automatic grants skip the outpost and
goods the village can produce locally. Existing villages default to off.

After ordinary vacancies are filled, a staffed physical Auto warehouse can
take on extra couriers for actual outstanding deliveries. The supply planner
checks the uncommitted stock, route, destination capacity and spare staff slots
after planning the existing crew's trips. A staffing forecast reserves no
items. A subsequent observation must issue the trip. The existing critical
assignment rule can return a spare courier to an essential vacancy, while the
last courier stays at the depot. This also works without garrison orders.
When a full warehouse has no stock for the current construction request, the
planner can forecast one direct trip to the builder hut from a reachable
producer. The forecast checks the producer's remaining surplus, the actual
source-to-hut route and the hut's remaining space. A blocked trip, a promised
delivery or stock reserved for production cannot fund another courier.

Population uses the same active-minute ageing and family rules after
migration, without offline catch-up. Planning submits sites and upgrades through
the existing schematic, control, queue, builder-credit and placement journals;
pause preserves accepted work and blocks new activity.

`CivsAutonomousPlacement` tries at most 64 centre-facing candidates, reserves
future building bounds, field space and entrances, and admits at most two searches.
`CivsAutonomousTerraform` ranks median-height terraces and nearby levels by their
earthwork cost, then plans a graded connection from an existing entrance. A selected
site cuts natural ground, fills voids above a solid foundation and clears approach
headroom. A bounded 24-block downward tree scan separates soil height from crown
height. Nonpersistent foliage and logs below that foliage may be cleared; bare
log structures and persistent player foliage are refused. The exact journal keeps
that leaf evidence for revalidation and restart replay without producing drops.
Village vegetation cleanup surveys a loaded settlement once it is ready and
then at six-hour intervals. `PaperChunkSnapshotCapture` takes loaded terrain
snapshots through the shared native budget before the worker scan. Cleanup
skips the entire volume of each building, including trees planted there later,
and rechecks the bounds before removal. [Village vegetation](src/main/kotlin/ru/arc/civs/CivsVillageVegetation.kt)

Route steps move one horizontal block and at most one vertical block;
the starting support and standing space remain unchanged. Three-block shoulders
are prepared where natural terrain permits. The existing navigation solver checks
native collision snapshots with the proposed terrain overlaid before admission.
This proves a route on the prepared ground, rather than requiring it to exist
through the unmodified hill. A pinned legacy town hall SITE keeps its anchor and
receives the same preparation when activated; an active building upgrade retains
its completed footprint.

The Core queue meters each native scan step. `CivsWorld` also limits the four
concurrent scans together to 2,048 cells or 2 ms per tick. A resumed turn
revalidates world, ownership and chunk demand before reading more blocks.
Foundation captures check retained approaches first. The detached search rejects
missing or covered paid floors and keeps protected shoulders at their surveyed
grade. Future reservations can still be graded. A blocked intermediate floor found
during native capture becomes an obstacle for the rest of that search. A fixed
SITE can refresh its approach once without moving. Mandatory columns still receive
fresh native checks. New paving rectangles stop at unusable paid floors, leaving
accepted streets and their journals untouched.
Rectangular height surveys append columns in scan order to an array sized for the
validated bounds. Sparse water probes keep their explicit coordinates. The
detached route search takes its own copy before applying proposed terrain.
The height field is limited to 65,536 columns and a deterministic radius of at most
127 even when the city's radius grows. Each selected draft captures at most 131,072
cells and changes at most 32,768. Cut or fill is limited to 24 blocks relative to
the surface, with a further bounded 24-block search for foundation support. Route
search expands at most 131,072 fresh states (stale queue entries do not count)
and retains at most 256 route positions; no
chunks are loaded or generated by planning. Water, bedrock, foreign structures,
containers, registered storage, other reserved footprints and fields, border or
Lands denial remain hard boundaries. An unsupported deep void or disconnected
protected region can still refuse a candidate. New sites and upgrade expansion
cells use a short input blacklist; filled containers remain protected inside an
owned upgrade footprint too.
An explicitly selected new town-hall site placed by a current administrator
persists `adminPlacement` in its captured plan. Its optional journaled foundation
attempt may fall back to the selected terrain as-is; confirmation and later
construction recapture do not apply automatic natural-terrain heuristics to that
intent. Source integrity, native bounds, Lands and existing container contents
remain checked, and administrator permission is rechecked before founding commits.
Final schematic capture and earthworks share the input terrain blacklist.
Ordinary materials, including ores, are eligible without a material allowlist;
bedrock, technical blocks, liquids and data-bearing cells remain protected.
An autonomous building and its doorstep treat ordinary ice, water and lava at
or below their own grade as gaps. A cut through a hill can also expose a
flooded cavity under the approach. The three-wide route profile authorizes
liquid fill up to each lane's floor. Capture finds solid bearing and journals
bottom-up fill before the schematic, using the existing scan budget, ownership
checks and restart cursor. Recovery accepts an already completed fill.

A grid street leaving the town must clear both post strips of its gate, including
the diagonal shoulders of a turn. An exposed inlet can be crossed on the fixed
axis. Keep the five-row opening and its four-row aprons level above the observed
water. Capture can look down up to 28 blocks under those 39 road columns and
the ten post positions. Only low, submerged or icy gaps at the posts may be
filled. Dry strips remain untouched. No post is assigned to the paid street.
The existing detached survey retains the observed water level. The native
capture still has to find a bed and prove the full width through the gate.

Displaced liquids and the complete gaps under the posts must match the capture
at site acceptance, route validation and the first write. At a signed crossing,
ordinary ice and a water source may replace one another at the same position.
A paused builder may resume that paid slice without taking its supplies again.
Flowing water, lava, other ice and new obstructions do not qualify. Explicit
administrator placements keep their optional earthworks policy when an existing
site starts. Above-grade fluids, roadside banks, decorations, walls and
waterlogged blocks retain their normal protection.
Accepted earthworks may replace eligible terrain through the same paid receipt
without drops or refunds. The construction output palette remains separate.

For new Auto plots the admitted shortlist also accounts for the height of
artificial faces at the edge of each pad. The surrounding survey can supply up
to four changes of elevation over five blocks, within the original capture budget
and a ceiling of 512 extra columns. The width of one shelf varies gradually
along each face. Coordinates determine its position across restarts. Corners
share the same height calculation on both axes. Farm checks use the surveyed
parcel including the field, with the cultivated area and irrigation protected.
An accepted optional slope is recorded in
`platformEdgeCells`. Each signed cell requires its captured or completed state,
allowing ordinary dirt to grow grass, grass to lose its cover and the snowy flag
to change. For a routed plot, each surveyed bank can cut up to five blocks
above its step within the same horizontal limits and total write budget.
An adopted plot can trim a one-block lip one or two
blocks above the unbuilt garden walk. The contour still needs a single
unpaid garden reservation, a clear natural column and a completed parent.
A deeper cut above the future grade, a shared route and a paid crossing
stay untouched. The same terrain limits and native inspections apply.
The Auto2 replay adds five such columns to the builder's yard, two free
terrain batches. The same 21 paid stair blocks consume 21 cobblestone
across the yard and forester orders. No extra item, coin or reward is issued.

A single layer of snow, short grass or a fern can cover the first fill or
the top of a cut. Record that cover with its own position in the journal.
Only paid replay can find light cover in place of already excavated soil.
If it regrows directly above a cut, verify both cells and spend a separate
tick clearing the immediately preceding signed air target. The lower cut
keeps its cursor and cost. An unsigned cap, a second layer and an occupied
cell still block that operation. Submerged foundation cells stay exact.
Recheck adjacent fluids, attachments, gravity and protection on the tick
of each write. Older plans lacking that field retain their original contract.
At startup, an autonomous earthwork paused by `world-changed` can resume after
a read-only check of its current captured batch. Require natural regrowth at the
first pending edge cell, or in an applied prefix followed by an untouched
cell or batch end. Reuse the saved cursor and reservation. Normal placement
rechecks each write in sequence. A refused save admission schedules another
proof after five seconds. An unknown write outcome never does.
The first SITE recapture follows the same rules as initial placement.
On an autonomous founding hall the shoulder can only extend from a two-layer
cut or fill on the footprint. Both final capture and plan loading check the
unbroken chain to that rim, including changes to the captured before images.
An unavailable optional shoulder leaves the mandatory foundation intact.
On a routed cut a single pocket of dry air directly under natural turf may
separate the top from the soil below. The pocket has no write or charge.
Capture and each remaining cut in that column recheck the gap, including the
last turf edit after a restart. A changed gap blocks the batch.

On long straight walks the final height follows sustained relief across the
street, preserving the chosen horizontal route, doors, landings and shared
crossings. At a door served by two consecutive level lateral steps, the paid
apron stops at the shoulder. Unconnected plots reserve the full approach.
The same rule applies to resident standing cells and future pavement targets.

An existing paid street requires retained evidence for all three rows across
its width before changing its profile. Recheck shared owners before accepting
the first payment and on recovery. A missing source excludes the dependent
section. A support, fire or permission check cannot be reused across native
calls. A survey proving inadequate funds for the exact selected column releases
its builder to development. An incomplete survey cannot prove a shortage.
The same bounded upkeep pass examines unfinished coarse dirt on both shoulders.
Landings remain level where a complete stair row cannot be proved. The hall
approach removes immediate reversals in walking routes before checking the
shared junction. No background pass redraws a finished street.

For an intact ordinary dirt path outside the building, the upkeep probe reads
the surface material and checks all four blocks overhead. Clear air needs no
block state strings. Any obstruction goes through the usual clearance checks
with its exact state. Flights, shared gates, forks and forecourts keep their
full checks. No probe result survives the call.

An additional building may share a stair landing when its saved route proves
the same approaches, direction and three walking lanes. A transverse turn or
a missing capture blocks that work. Rebuild the same target from all current
routes before replaying a repair. Neighbour updates may turn a covered path
into dirt. Accept this support only under an exact installed tread. An empty
stair position still requires the original street surface.

For existing artificial edges, the console can preview a single bounded repair
with `civs repair-platform-edge preview <city> <building> <face> <first> <last> [1|2|3|contour|terrace|slope]`.
Use two UUIDs or an exact pair such as `name:Auto2 type:BUILDER_HUT`.
Each selector must match exactly one record, including at apply time.
When a builder is finishing a placement, the console can wait up to 30 ticks
after the usual city queue. It holds no reservation while waiting, rechecks
the target at handoff and never retries a survey or a write. A rejected
street source reports the failed ownership or geometry check in `streetCheck`.
The proof includes the original identifiers. A dry cut may remove a single
snow layer directly on the recorded soil if the layer is still present,
unoccupied and writable. Thicker snow or a changed surface stops the repair.
Select a compass face and 4–24 contiguous coordinates along it. A steeper
terminal join of 2 or 3 is available only for a deep cut. The default join is 1.
For a completed hall, `contour` follows the same bands as a new foundation.
An interval ending at a corner includes up to five extra rays on that end.
All rays together must fit the 24-ray limit. An existing bank on the other
face must support the new join. A one-layer fill record can justify only one
block in its own first row. Separate cuts from fills before previewing.
On other plots `contour` can finish a single cut corner between two
already graded flanks. Both flanks, the corner base and the lateral joins
must still have support and headroom. It cannot extend a high edge into an
unverified neighbouring plot.

Use `terrace` only for a high bank beside a retained straight road. The
surveyor checks all three lanes and the untouched grassy lip at distance
three. Only the two natural strips closest to the yard can be cut. Divide
the four to six blocks of rise into three steps, rounding down toward the
yard. A rise of five becomes 1, 2, 2. This is a landscaped slope. Residents
still use the stairs on the street. A queued alignment, an old route, a
reserved port or a change in the confirmed owner can veto the repair.
Multiple retained streets must each prove the full span with identical
treads. A hut with a moved control still needs both control records, the
same footprint and a fresh proof binding the original and current building.

Since 0.1.424, an upgraded co-owner may keep its signed road if both
controls, footprint, doorway, rotation and schematic family agree. The
original and current control positions can differ. The founding capture
and completed payment must still agree. Compare the public, paid and
founding walks through the whole frontage and one centre on either end.
The full three-lane floor, height and stair facing must match inside the
frontage even when a hall projection or a distant paid repair changed
the route elsewhere. A local mismatch or an overlapping active owner
missing from the public walks stops the cut. Retired wall approaches and
redundant road approaches use the same retirement proof as the public
network and retain their previous recovery semantics. The proof covers all distinct
walks and both building records. Keep 0.1.424 or later available for these
new receipts. The proof format for existing accepted cuts is unchanged.

For a completed hall, a compass face with `slope` selects 6 to 26 rows
along the straight cross street, including two unmodified terminal rows.
Supply world X values for north or south, world Z for east or west.
The signed route supplies all three walking lanes. Only the natural hillside
outside them may be cut, at most four columns deep. Rejoin the retained
surface within one step on either axis. A single ridge between a stair
and a lower yard can meet the stair flush. Native treads, reservations and
the recorded state of each changed cell are checked again during replay.

For a completed hall, `street <first> <last>` previews a zero-based page
of up to 96 legacy level lanes, ordered outwards from the intersection.
It finishes only the confirmed bed at the same grade or the exact public
threshold of a signed walk. The level row below a straight flight also
qualifies when all three treads belong to the same route and match their
actual block states. Keep all three as read-only witnesses even if the
page contains just one landing cell. A receipt without
the landing flag replays the original ordering and its original page, even
if new work would now include more lanes. A permanent hole, curb or step
needs its own repair. `skipped_by_reason` counts excluded native cells on this
page from the same world snapshot. It does not cover the rest of the town.

New pages in 0.1.422 may include an existing signed surface on a shared
route when a queued or active first build only passes over it at the same
grade. Exclude every work column, water foundation, approach, gate, transit
point and builder standing area. Keep the original exclusion rule and page
order when resuming older repairs. If a plot changes while paging, preview
the affected pages again. A receipt created with shared routes requires
0.1.422 or a later compatible build for recovery.

Since 0.1.424 new STREET previews may also recognize an owner's own bed
after one level upgrade. Both building records must have controls and the
same geometry and schematic family. The original signed route must still be
current. Exclude the hall threshold, contested heights, reroutes and floors
claimed by a different owner. The page proof binds the old and new buildings
and route. Older receipts retain their original selection and page order.
A reservation for a plot, wall, gate, field margin, container or control in
the same town now skips only the affected lane (`reserved` in the summary).
The native check repeats the same protection before any write. Region,
occupancy, overlap, mine and forestry checks still apply to the transaction.

Since 0.1.425 a new STREET page can also cover the middle of a flat T
where an upgraded house turns off an older through road. Require both
signed routes, the three matching floor heights, a straight paid crossing
and no third claim. Both side lanes must either be in the same repair or
already be paths. Keep those finished paths as read-only witnesses, even
across a page boundary. An unfinished side reports `incomplete-entry`.
Finish that side first and preview the junction again. Earlier receipts
omit `sharedEntries` and retain their page order. Recovery of a receipt
with this flag requires 0.1.425 or later.

Since 0.1.428 a fresh STREET page can distinguish a second house walking
along the avenue from a second builder claiming the same ground. At a turn
two to four blocks from a refitted house, require a single signed bed across
the whole row. Each through route must keep the same five straight, level
centreline positions in both the original and paid profiles. A grade change
elsewhere may remain in effect. Bind all participating plans, buildings and
routes to the preview. Exclude new work, occupied columns, stairs, water,
gates and other doorways. Only the middle can gain eligibility. Keep both
side lanes as witnesses unless the same transaction finishes them separately.
This explicit repair adds no simulation scans and consumes no extra stock or
currency before or after the change. Older pages omit `throughEntries` and
keep their indices and proofs. Recover new receipts with 0.1.428 or later.

Since 0.1.426 the builder clears rooted plants directly over a planned,
level andesite sidewalk. The existing column scan has both plant halves.
It checks the cover for removal, reserves room for the entire column and
records the tip, base and stone in that order. The ordinary rules for a
plot edge or a hillside cut are unchanged. Terrain audits report
`vegetated_curb_gap` for visual review. A finding grants no write access.

For existing grid streets, run
`civs repair-platform-edge preview <city> type:TOWN_HALL CURB 0 31`
from the console. The page covers up to 32 gaps between signed curb
blocks. Each gap must have a rooted plant on level grass, stable soil
underneath and a complete three-block footpath alongside. An inside corner
needs both streets. At the board, the three newly opened lanes and their
signed board capture remain witnesses. Original, active, paid and future
routes, plots and park entrances cannot be filled. Only the exact preview
can be applied with `apply` and its proof. The native transaction rechecks
ownership, occupancy, witnesses and changes on replay. Keep 0.1.426 or
later while these receipts or curb construction orders are pending.
This is a one-off terrain correction. No per-tick scan, resource debit,
drop, contract reward, player currency or change to paid repairs is involved.

Since 0.1.427 the curb allowlist also includes the 48 variants of leaf litter,
pink petals and wildflowers, plain moss carpet and pale moss with a base
and no sides. Keep 0.1.427 or later while orders or receipts with these
covers are pending. Moss climbing a wall and attached growth stay in place.

For a console that should see only counts, use
`civs repair-platform-edge review name:Auto4 type:TOWN_HALL CURB 0 31 <request-ms>`.
Supply the UTC Unix time in milliseconds at issue, after activation and
no later than the server clock. A new review replaces the single pending
offer. On `ready`, check the page, exclusions, floor and cover counts.
Only then run
`civs repair-platform-edge confirm name:Auto4 type:TOWN_HALL CURB 0 31 <request-ms> <floors> <covers>`
from the same console within 180 seconds, repeating the original time and
both counts. For street paving replace `CURB 0 31` with e.g. `STREET 0 63 snow`
in both commands. The server keeps the proof in memory, consumes the offer
before dispatch and uses the same checks as preview/apply. The reply
`ARCCIVS_STREET_COUNTS` carries numbers only. A successful write reports
`committed`. Verify with a new review. A page with no changes is `current`
if complete or `blocked` if cells were skipped. After `retry` or a missing
reply review again with a fresh time. Investigate `rejected` locally.
No proof, transaction ID, position or failure text needs to leave the node.

For a snow-covered street, use `STREET <first> <last> snow` in the console
preview and the same arguments before the proof in apply. Limit this mode
to 64 lanes so that all covers and floors fit the 128-block write budget.
It can remove exactly one snow layer immediately above a selected dry bed
with air above it. Skip deeper snow, obstacles and unsigned beds. Profiles
count the `path_cells` floors. The `thin_snow` covers precede those floors
in the same journal and both contribute to `changed_cells`. A changed
preview must be surveyed again. Keep 0.1.424 or later for recovery of
new receipts. The ordinary STREET mode continues to skip all snow.

Use `apron` instead of the face and coordinates to preview retirement of the six
surplus cells of a raised side entrance. Apply repeats the preview with
`apply` and the returned proof as the final argument. It requires the retained
capture, current permissions, unchanged native witnesses and empty work space.
The inventory journal persists the base settlement and repair intent before
the first edit and verifies at most 128 writes in the affected region records
before retiring the receipt. No background scan is scheduled by this operation.

The write limit counts blocks, not chunks. A 79-block STREET page on Auto4
touched nine chunks. Since 0.1.423, terrain saves group all changes to a
chunk together and verify at most eight chunks at once, in sequence. The
same durable receipt and world locks cover every group and the final native
state check. A later failure leaves the full receipt available for replay,
including pages created by earlier builds. Each `platform_edge_persist`
acknowledges one group. Count `platform_edge_repaired` or, after recovery,
`platform_edge_recovered` once for the completed operation.

On startup, a paused `platform-edge-obstructed` order gets one read-only
probe of the retained batch. Resume only if the next pending cut or fill
belongs to that signed edge and passes the current world checks. A dry
path or lower tread normally matches its recorded route and height.
The probe keeps the original payment and work cursor. The last obstructing
face and material are available through `debug stalls` for that paused batch.

Since 0.1.428 a reserved bank cut followed immediately by signed turf may
also run beside a different street. A dry path must stand on its own solid
ground with air above. Its column must be outside the route and all planned
work. Stairs and mismatched grades remain protected. Check all neighbours
and the lower turf bed before continuing. Only an obstructed batch builds
the temporary footprint, checking at most 128 plan entries per scan step.
An isolated layer of snow over that soil, inside the accepted bounds and
clear of other targets, can be removed with the usual permission checks.
The source of the layer cannot be inferred. No other unplanned cover qualifies.
Clear snow on a separate tick without advancing progress, then recheck the
cut. Only finish the signed turf with a snow-free top if the space above
is clear. The probe never writes, and replay uses the same reservation,
stock and work count. No new player currency or additional materials apply.

During road projection, compare optional height changes with both the
original walk and the last paid route, including linked owners. A proposal
without a valid transition is counted in `refused_grades` and reserves no
columns. Independent repairs and building access remain available.

For ongoing QA run `python3 -B scripts/audit_settlement_terrain.py --layout layout.json --output findings.json scan.json`
on a terrain layout and a player block scan from the same settlement and build.
The offline report checks the street width, stairs, landings, edge profiles,
seams and corners. A transverse andesite strip needs three through lanes
at the same height on both sides. At a noticeboard terminus, check two full
approach rows and require the barrel, its paved support, both wings and the
timber and sandstone frame behind it. Without a layout, rule out high roof
edges by checking the adjacent landing height. A high stair bank needs a complete flight
starting at a visible three-lane landing and measured soil at least two blocks
above a tread. The adjacent bank is evidence only, even when it lies outside
the road footprint. Inspect flagged coordinates from both sides in a loaded
scene. Compare the same native cells and actual travel before and after repair.
Identical findings from independent scans list the other scan numbers under
`also_in`. Partial views are never stitched together to infer a defect.
Missing coverage, planned grades and jobs awaiting material cannot establish
a hole or completion on their own.

Economy review for the terrain changes keeps the existing building price and
the existing upkeep cost before and after. Physical upkeep charges one
cobblestone for the column and one per added support. Legacy upkeep costs one
STONE. Extra terrain consumes builder work within the ordinary batch limits.
Console landscaping produces no items, stock, XP, refunds or currency.
The change in coin and premium-currency payouts is zero for every operation.

`CivPlacementPlan.terrain` stores exact before/after earthwork cells separately
from the original schematic snapshot. Its deterministic builder batches precede
all schematic batches: the approach advances from its existing source, followed
by the terrace. Cuts run top-down and fill runs bottom-up. The saved batch cursor
and preparation workplace resume the same journal after interruption. Subsequent
schematic batches retain the proven exterior entrance as their workplace until the
whole building finishes, including when its authored control is above a future
interior floor. A native
write rechecks identity, permission, protected cells and exact before/after state.
Schematic before-images at overlapping cells refer to the completed earthwork
state. Terrain creates no block drops or cash reward; the fixed building price
and aggregate wood/stone/food production rates are unchanged. Source tests cover
uneven terrain and replay safety, and are separate from native-client visual
acceptance of a constructed village.

Indoor planning runs on the blueprint executor. Floor discovery reads each
cell in the lazy schematic list once and reuses material names for the life
of that analysis. The initial flood records both reachable stances and their
parents. Only alternate barrel positions need a second flood. They can share
ordered local edges, but each retains its own blocked feet and head space.
Each horizontal plane reuses its shelter mask and a single bounded queue.
Buildings without machines skip the separate workstation graph. None of these
structures survive a source analysis or replace the live access check.

Console village search has eight finite, disjoint pages of 192 deterministic
candidate positions. Continuation batches 0–31 select a page and one of its four
48-position starting tiers. Pages zero through three retain their original
coordinates and 3072-block radial spacing. Pages four through seven repeat that
bounded radial extent with directions shifted by 11.25 degrees. Each explicit search
keeps its existing 8192 chunk-request and two-pending-load limits. Reference,
prefix and ordinal still determine city identity across every page, so a partial
result resumes without a second founding reserve. Every selected site still
requires the complete layout and strict native foundation and volume proofs.
Relief remains a ranking penalty rather than an absolute admission limit: a
natural hillside can still receive a complete graded plan through the existing
terraforming policy. Existing trees improve ranking and remain visible in search
receipts, but are not required for founding: foresters can establish new trees
from saplings. The dry-column and raw connectivity checks and every final
foundation, volume, route and full-profile proof remain required.
Console administrators can request `civs village-search-cancel` while the host is
draining. Its structured reply reports the current cancellation state; the
existing founding and lease lifecycle finishes any entered commit and releases
the search-owned chunks before reporting the search inactive.
Default style preference is nordic, medievaloak, birch, original, acacia, then
medievaldarkoak and the remaining supported themes. Existing city styles are
retained on continuation; an uncreated ordinal prefers an unused supported theme.
Full shortlisted candidates rotate through the remaining requested styles, so
an unsited earlier ordinal cannot monopolize every proof. Each candidate still
receives one full proof; its ordinal remains fixed across asynchronous checks
and the existing raised-foundation retry. Committed ordinals are skipped.

An initial autonomous SITE town hall prepares its exterior entrance through the
existing `pendingControls.approach` receipt: at most three strictly proved cells
at the entrance floor, feet and head, using DIRT/AIR. The receipt is durable
before native writes and every native before/after image and permission is
rechecked before any cell is applied. An eligible initial hall with a retained
ordinary founding plan can recover the same approach after fresh strict
foundation and volume capture. Recovery retains the existing barrel and its
contents; it does not repeat the founding reserve. Finished buildings, pending
construction, inventories and controls retain their existing fences. Later hall
construction captures fresh terrain rather than reusing the initial before-images.

Completed building captures retain the executed terrain journal, including a SITE
recaptured before its first payment. Later roads preserve these earlier route
columns and entrance grades; their shoulders cannot bury them, and new footprints
cannot cover them. A bounded legacy repair derives exact inverse writes from
later retained journals that obstruct older completed approaches. It runs
independently of new construction, processes at most 512 cells and writes at
most one block per tick. It preserves changed blocks and rechecks protection
and active construction or inventory claims before each write. A blocked cell
delays its repair while another construction project may proceed. The repair
grants no items or builder credit. `autonomous_access_repaired` reports its counts.

The `civs` and `city` command roots share one sender check. `admin` requires
an online player or the local server console with both `arccivs.use` and
`arccivs.admin`. The chat summary uses owner counters without visiting city
records. The existing city management dialog remains accessible from the
settlement menu. The explicit `admin layout <city UUID> [terrain]` export
retains those permissions and returns a localized confirmation.

Only the local server console with both permissions can use or complete
`debug` and `debug-*`, including `debug layout` for lab scripts. The default
`civs debug` response keeps the `ARCCIVS_DEBUG` overview envelope and reads
aggregate counters and configured limits without collecting city rows,
touching the world or appending history. Explicit `debug overview` keeps the
detailed format. During shutdown only the lifecycle state is sampled.

`civs debug counts` accepts no filters. Its state contains only integer
totals for the first eight settlements, including autonomy stages, target
types, construction phases, pending supply, residents and assignments.
Compare `sampled` with `total` before using it as a whole-server count.
Absent counters are zero. Assignment does not prove a worker is moving.
The query has no history, identity fields or free-text diagnostic values.

`civs debug stalls [city UUID]` gives the local console a bounded
snapshot of progress, queue and road ownership. Without a filter it includes
up to eight settlements with no names, coordinates or IDs. Compare the current
phase with the last failed attempt and its recovery time. A successful plan
does not imply a completed building. The two retry clocks refer to ordinary
development and plan extension. Trace records are transient and hold only a
failure code, operation, exception type and source location with attempt counts
and timestamps. They are cleared on pause, removal or reload. The read neither
requests a survey nor advances a job. Use `civs debug roads <city UUID> [worker UUID]`
for details. A native `terrain` capture still requires both filters. These
focused sections stay outside `debug all`.

`civs debug autonomy [city UUID]` reads cached goal, stock, retry and placement
progress and the last bounded placement result without starting work. `autonomous_goal_selected`,
`autonomous_goal_queued`, `autonomous_resource_delivered` and bounded
`autonomous_development_stalled` WARNs expose actual accepted transitions.
The earlier [design proposal](docs/autonomous-settlement-design.md) is historical;
its player-supplied exact-item economy is not this implemented variation.

## Shared settlement runtime

Owners with `arccivs.testing` can persist three per-settlement testing switches in
the management menu. Chunk loading defaults on for legacy cities and still requires
`arccivs.chunkload`; immortality and automatic construction supplies default off.
The latter two require the owner's current world permission through the existing
15-second refresh / 30-second allowance cache. Immortality clamps accepted damage
to one remaining health; it does not resurrect dead residents. Automatic supplies
cover only the deficit of the current captured construction row after local hut
stock and builder bags, fit real builder bag slots, and commit through the same
inventory journal. They are explicit administrative item issuance, not ordinary
production. Disabling or losing the permission stops new issuance. Console-only
`civs settings <city UUID> <setting> <on|off>` supports bounded operational setup;
the service still checks the owner's testing permission when enabling a setting.

Delivery verification checks the exact pinned ArcCore host JAR. The shared
API must be byte-identical to that host API. [Core libraries](arc-core-consumer.toml)
and [ArcCore host version](build.gradle.kts).

ArcCore provides lifecycle management, scheduling, SQL, atomic files, localized
text, native dialogs and tables, packet displays and the host-owned asynchronous
schematic service. Human residents use Core's `PaperPacketNpcs` and
`PacketPlayerNpc` with bundled signed skins, equipment and work-only arm swings.
No resident Bukkit entity, native inventory or hitbox is registered. Core owns
profile/spawn/metadata packets, viewer/chunk lifecycle and validated interactions;
ArcCivs owns authoritative positions, paths, work and health. Resident and corpse
actors explicitly opt into ArcCore's passive public scene observations.
The lifecycle publishes at most 32 current settlement anchors (name, world UUID,
center and radius); pending deletions are omitted. Observers receive appearance
and visible equipment only, with no stock, membership or private inventory.
The separate public entity-information source accepts only requested, in-bounds,
live default-visible resident IDs (`packet-npc:<profile UUID>`). It exports the
current nameplate profession/status, settlement, existing home/workplace and
health/hunger as detached Russian plain text. Corpses, cargo, stock, inventories,
owners and members are omitted. Queries use bounded current memory only, without
world loading, planning or IO; lifecycle close unregisters the source callback.
Resident nameplates and courier parcels attach to the same packet actor through an admitted per-viewer
carrier lease. The first nameplate line shows the resident's profession and name,
the second shows the current action, and the third shows health and hunger.
The label background uses alpha 200/255. An assigned resident waiting for
materials, a new order or guests keeps that explanation. A miner's walk
between orders still reports real navigation failures. Surface production
and a thin roof have separate captions from actual excavation. The short
handoff between completed actions carries the same caption.
Skins are stable per worker UUID; no profile network lookup occurs.
Successful construction callbacks and the bounded CivsWorld terraforming/repair
writes publish passive changed-chunk hints. Other native changes remain covered
by the observer's periodic refresh; no observation authorizes or repeats a write.
Work props never enter city storage. Supplied personal tools, armor, food and consumables are recorded separately in the city snapshot. Residents expose a native
inventory menu backed by 33 saved slots: six equipment slots and 27 bag slots. Quick transfers preserve
item metadata and use the same inventory journal; returned items go to the player's
inventory, not the warehouse. One bread restores six hunger points. The legacy supply
action offers up to 16 bread; the native bag uses its actual slot capacity. Armor
equips native slots; a supplied matching iron work tool reduces incoming
damage by ten percent. Props alone confer no bonus. Residents start with 20 health;
each new completed profession cycle earns one internal point, or two for the
resident's stable UUID-derived aptitude. Ten points form a level, up to level five.
New observed training is capped at 10 for hall/tavern residents or 20/30/40 for
HOUSE levels one/two/three; retained historical experience is never removed.
Null-life receipts keep the legacy one-point/cap-40 rule until a new awake minute.
The highest profession level adds two maximum health
per extra level, up to 28. New cycles train the currently assigned profession;
skill progress is persisted separately by profession and remains after reassignment.
Old cycles grant no retroactive points. Production
recipes consume actual inputs; gathering requires the corresponding world work.
The worker tool request is derived from the current active assignment and equipment,
not a persisted quest or reward. It transfers one real matching tool: lowest material
tier first, then the existing enchantment/durability ordering. The debit uses the
existing native inventory journal. Consumable requests target one native stack,
minus personal and local stocks; ingredients missing for the next recipe take
priority over reserve top-ups. The same red/green request action appears in the
resident card and building menu. Personal donations accept partial amounts and
consume carried plain ingredients before the warehouse remainder in the existing
work receipt. Renamed/custom supplies are excluded from automatic consumption.

Damage from players, monsters and the environment enters the virtual resident
damage owner. The actor stops work while its injury waits for the current city
write; health or permanent removal is committed before visual health/despawn changes.
Failed/unknown injury commits remain frozen until a successful canonical reload.
Awake, observed residents with at least 18 hunger recover one health point per
four observed seconds, up to their personal maximum. Recovery is persisted before
publication, uses no native regeneration and adds no hunger drain. Missing observations,
pause, viewer/chunk retirement and restart discard unfinished recovery time; they
preserve stored health and personal inventory and cannot resurrect a dead worker. Nearby idle
monsters approach residents through bounded round-robin checks; existing monster
targets take priority. `CivsResidentDamageEvent` is the cancellable integration
boundary for virtual residents; native `EntityDamageEvent` listeners do not receive
fake entity events. Player attacks also enforce world PvP and optional Lands
attack permission. Death destroys carried
supplies without drops or XP and frees the job/population slot. Free arrivals
refill vacancies below five residents, including before hall completion. Above
five, opposite-sex adults form families in completed houses: 20 active city
minutes per birth, then 40 to adulthood. Children use half-scale player NPCs,
play and wander, and cannot take jobs. Progress never catches up offline.
Awake adults, including idle residents, lose one hunger per observed minute;
children lose one per two awake minutes. A native tavern visit uses an authored
chair at a full-block table. The innkeeper transfers real food from a container to
its own bag, then to the seated guest; eating requires the configured continuous
observation period (four seconds for bread). Bread restores six hunger per item.
Unavailable service can use the resident's existing carried reserve at its actual
safe feet. Retained closed-mode Auto receipts keep their accepted FOOD debit.
The actor rechecks the exact visit on the durable write lane; unrelated city
revisions do not cancel it, and duplicate callbacks cannot eat twice.
When a shared store cannot supply a full pickup and leave one portion per
other hungry resident, active requests compete for single portions. Hunger,
time awake since the last meal and resident ID break ties in that order.
The short-lived queue belongs to the actors. It grants no food or ownership.
The transfer checks the live slots again and a meal still requires eating.
Both the five-tick work pulse and the twenty-tick owner pulse advance the same
resident observation clock before updating actors.
Residents collecting food for themselves can take it through a wall when their
feet are within three blocks of the selected container's center. They can stop
there on the way to the container. The transfer debits its actual inventory once.
Outside that radius, the route searches for a reachable place to collect the food.
Before asking the owner to check a sightline, the search can offer an adjacent,
already reachable stance inside the pickup radius. If that stance is occupied
or invalid, the original sightline candidate stays available for checking.
When it reaches a potential pickup position, the navigation owner checks the
actual feet, container reach and other residents' reservations. If a position is
blocked, the same search continues around the counter. Residents wait when
there is no available approach. An innkeeper collecting food for a guest still
needs ordinary eye reach.
Living-worker pickup uses the same 0.13-block floor tolerance as packet movement.
Corpse placement and resurrection use their existing 0.02-block tolerance.
An interrupted work detour returns to its existing target without earning travel
time or losing already observed work. Child lessons likewise require four fresh
seconds after interruption and grant at most ten education points before adulthood.
Hunger at or below six doubles work time. Family, hunger and
member-name changes use the existing city write queue, without starving behind work.
`CivsResidentNavigation` separates terrain capture, an asynchronous A* job and
the packet movement controller. Up to 48 pending routes share one Core bounded
worker. The worker consumes detached section palettes and collision shapes and
can run explicitly detached permission and support-cost callbacks. Main owns
Bukkit access and native route callbacks.
Small demanded neighbourhoods are captured on the owner thread through the
service's shared `BudgetedTaskQueue` (by default 10,000 operations or four milliseconds per
tick across native work). The same queue runs world scans, field work,
maintenance and physical stock counts. Field work and maintenance each keep
one pending pass, yielding between jobs. Movement keeps its own tick cadence.
Chunk readiness for route envelopes is shared within a movement frame and
invalidated by chunk events. Actual strides and arrivals still check live terrain.
Earthwork surveys use the same fixed cube and dirt path shapes as navigation.
Unknown shapes, farmland and waterlogged variants keep their native checks.
The scan records the exact current block state and still checks ownership,
protected blocks and pending receipts before admitting an edit.
A standalone navigation owner uses the same configured
limits. These are aggregate budgets between indivisible native calls,
not a promise that copying collision geometry is free. Each route admits at
most 4096 search nodes and 32768 captured cells. Missing chunks are unavailable;
search never loads them, and an unknown frontier cannot prove that no path exists.
A trip across a completed town wall can use the far side of a public gate as
an intermediate destination. The ordinary pathfinder finds the crossing and
then continues to the original destination. Passing the gate grants no arrival
credit. The movement controller checks each crossing against the actual blocks.
On a long public trip the resident can start walking while A* is still looking
for the destination. As the same search checks more ground along that branch,
the movement controller can append steps without interrupting the current one.
These steps grant no arrival or work credit. A cheaper branch found behind the
resident can rejoin the current straight street. The owner checks at most eight
queued steps against the first 256 final steps for an identical directed walking
edge. It preserves the live waypoints through that edge and replaces only the
unused tail. Every remaining step keeps the usual live validation. A successful
trip can teach the route actually walked. A crossing at just one point, a
reversed edge or a different traversal cannot splice the paths. If no safe
join exists, the next search starts at the resident's actual feet.
A per-job heuristic weight preserves ordinary cost ordering for trips up to
32 blocks, then rises linearly to two at 64 blocks. This retains local road
preferences and follows MineColonies' bounded search approach for longer trips;
minimum-cost routes are not guaranteed there. A node/capture limit on a long trip may
return a validated segment that makes meaningful progress toward the original goal;
reaching its end requests the next segment and never reports arrival or earns work credit.
Preconstruction access proof requires a complete route and rejects such a partial segment.
Preparation times out only without capture/search progress. Route-local terrain is
released on completion or cancellation. The shared cache retains immutable 16×16×16
sections with per-city LRU membership. Overlapping cities share section payloads.
`navigation.snapshot-sections-per-city` defaults to 1,024 sections and
`navigation.snapshot-sections-maximum` defaults to 8,192 across all cities and worlds.
`navigation.terrain-cache-blocks` bounds the legacy native-cell fallback.

Startup warming prioritizes developed buildings, worksites, mines and the area
near the city center. It then reads the terrain height map inside the developed
footprint to warm the surface between these places. The map and section reads
share the native work budget. `navigation.snapshot-warm-radius` defaults to 48
blocks around the center and zero disables warming. One warm item shares the existing
native queue and worker and uses spare cache capacity. The Paper API supplies a
temporary full-column snapshot. A warm batch decodes at most four requested sections,
releases that native snapshot and resolves shared static collision shapes. Searches
seed their initial corridor and probe halo from current cached sections. Missing
sections use the normal bounded capture path. A cold section made of air, common
full blocks and dirt paths resolves from immutable shapes on the worker. The
owner supplies the climbable tag set. Workers also look up exact BlockData
in the shared, owner-populated palette before requesting a missing shape.
Context-dependent boxes stay per position. Movement checks the current
block type on each step.

The snapshot decoder samples BlockData once per section for each of 16
explicitly listed materials with a single native state. Every other material
keeps its exact per-cell data, including snowy grass, oriented deepslate and
stairs. The lookup is local to the decoding worker. It preserves first sample
positions and palette order without a server-thread round trip.

Neighbourhoods share immutable cells within one search. A capture resolves
support costs before publishing its dense array. Later costs replace cell
references only in future captures. A standing node can reuse its first
edge value after each direction has run its own permission check. Connected
lookahead keeps its original order, including for a single frontier node.
That order affects both early walking and which tied branches fit the budget.
During the first two seconds of an unseen trip the resident can wait for
the final branch instead of stepping onto a provisional one. A ready path
starts immediately. A viewer entering packet range or a slower search
allows the early walk to begin. Leaving the area never stops a walk in
progress. The same monotonic arrival timer still guards genuine stalls.

The gravity pass reuses the already checked block at the resident's feet for
fluid, ladder and support decisions. Contact with an adjacent cell still needs
its own loaded chunk. Idle packets do not need a second position lookup when
there is no viewer. Cargo pickup and delivery keep their original priority.

A guard already at the selected post keeps watch there. Reaching a patrol
target clears the arrival timer for that target, so the next trip back
after a long watch has its own deadline. A failed walk keeps its old timer.
During a working patrol an unpublished road network can hold the guard
in place for up to five seconds. A withdrawn post or an expired wait
sends the guard back to work at the tower. Patrol movement checks its
own accepted grade and territory before stepping onto a changed plot.

Before offering a first turn, the search checks the next live alternative
within one ordinary step of the proposed cost. If the two streets start
in different directions, the resident waits for the full route. This
avoids committing to a turn that the final route cannot join after yielding.
The check uses the existing search queue and up to 32 parent links.

For level steps the worker can finish after a clear sweep covering every
sample column. The live mover can do the same for a bounded native check
with only clear space above the feet. Fire, liquid, a clipped bottom row,
an interpolation rounding past the envelope, or a possible collision keeps
the sample checks. Supplied geometry callbacks always retain their own reads.
Native movement data lasts for one synchronous check.

Search and packet movement share support checks on a level diagonal between
block centres. When only the edge of a foot touches a stair at a quarter
sample, the approach to that corner also needs support. Two such contacts
require support across the join. Ordinary level floors keep the direct checks.

On a downhill step starting near a corner, feet can lose contact before
reaching the far side of the next cell. For an almost diagonal move to a
block centre, search and path reuse both test the corridor after the first
gravity step. A dirt path can catch the feet after only 1/16 of a block.
The same corner check then runs at that height. A blocked corridor requires
a different approach. The live movement check still applies to every step.

Most searches read short vertical spans. A terrain column starts with a
small array and exposes a fixed range to each published probe. Columns that
outgrow the array retain the previous cells when widening. Each probe owns
its cost decisions. Later captures cannot change a published answer.

A neighbour whose feet lie inside a known full block still participates in
the directed collision check. The search remembers that obstacle to detect
an unannounced edit on retry. It skips preparing a second neighbourhood inside
the block and requesting its entry price. The skipped neighbour still counts
towards the lookahead limit. Unknown geometry, doors, ladders and partial
shapes keep their normal checks. Collision sweeps pass coordinates directly
to the lookup without boxing them at every sample.

When the worker can build the next set of neighbours entirely from sections
already supplied to the search, it can advance A* immediately. At the end
of a work slice it queues further computation behind other residents on the
same worker. Missing world data, a new walking segment, or a pickup decision
returns to the owner. Before accepting a result the owner checks for unloaded
sections consumed by the worker. A requested diagnostic recording keeps each
batch boundary for deterministic replay.

Terrain changes invalidate affected sections for future reads. An active search
keeps the immutable sections it has already used, so a nearby block edit does
not discard its explored nodes. The mover checks the next step against the live
world. A blocked step triggers replanning from the resident's current position.
An exhausted search can recheck a stale no-path result once in case a passage
has opened. TTL expiry uses `navigation.terrain-refresh-ticks` and recaptures
on demand. Chunk and world unload discard the associated cache entries.
An unannounced physical blockage refreshes at most 64 observed obstruction cells.
`snapshot_cache` and `snapshot_warmup` report cache membership, capacity and warming
progress. Cache and active-job byte and MiB fields measure exact primitive section-index
payload. Heap totals remain unknown and the payload excludes palettes, objects and
route data.
Cancellation and lifecycle
tokens fence late results; shutdown observes the owned worker's drain.
Edges retain a 0.6-by-1.8-block body, fractional support and the existing step
height limit. Detached standing candidates require the same centre support row
as packet movement. A tall shape below a carpet cannot offer a waypoint which
the native mover will immediately reject. Ladder entry, climb and exit are explicit actions: the controller
centres the actor before climbing. Door opening remains owner-thread movement.
On public journeys a resident can crawl through a dry one-block-high passage
with continuous footing, or use a grappling hook at a solid wall. Both actions
cost more travel time than walking. A reachable open gate remains the usual
crossing. The hook needs a continuous face and a clear supported landing and
can cover up to ten blocks of height. The resident casts before pulling up.
A crawling resident uses a low body and stands up where the ceiling clears.
Nearby viewers see the hook and rope and the resident's crawling pose.
Movement revalidates live collision and support before accepting a step and
spends a tick's remaining distance across clear waypoints, without
banking time behind an obstruction or cutting through a step or corner.
On descending terrain, horizontal walking speed and bounded falling velocity
advance independently. If a low ceiling blocks the next airborne stride,
the walker can finish the drop in the current column. This requires actual
support and clearance ahead at the landed height. Each downward step must
pass the ordinary permission, body, collision and gravity checks. An open
descent keeps its normal horizontal stride.
An interrupted ladder route can settle onto real support in its current column.
Preparation and replanning never consume the walking timeout or stall clock.
Capacity, capture and search-budget failures back off and retry without safe
teleport recovery. Work checks the actual position independently of planner
completion. A physically failed or stuck route may recover to a validated loaded
safe endpoint, resetting footsteps. A resident trapped at the bottom of a dry
one-block-wide pit can move to a clear, supported edge after a failed walk.
Their trip resumes there, with no work or delivery credited for the move.
Admitted physical cargo recovery in the isolated lab uses the ordinary native
storage feet height for both repeated unloaded-chunk and capture-budget failures.
A thin carpet changes the supported height, while cargo ownership, protection,
body clearance, retry timing and native unload checks remain authoritative.
A courier carrying physical items can unload from supported feet within three
blocks of the destination control barrel, including across a counter. This
approach permits insertion only into that barrel. Other containers in the
same building require the ordinary storage approach. A successful unload
still commits the exact shipment through the native inventory receipt.
The same arrival, work and cycle-token checks still apply. Resident movement
does not count toward trail wear. The optional Trails integration reads surface
speed multipliers and registers accepted road surfaces. Trails processes player
movement with its own permission, protection, progression and persistence rules.
Completed work trips teach a bounded shared corridor preference (32 cities,
512 outdoor cells each, 16 admitted cells per tick); authored buildings and
fields remain excluded. Support height includes paths and slabs.
Player movement is never cancelled or rewritten
by resident contact. Overlapping residents yield by at most 0.05 blocks per tick
into supported, collision-free space or a free side. Contact never writes player
velocity; even a trapped resident remains passable. Navigation still yields to
real players without creating native NPC entities. An accepted resident yield
and its bounded hold suspend the no-progress clock for both participants;
sidesteps never earn route progress or reset retry counters. Native world work
requires supported feet (including a valid ladder), a three-block eye-to-focus
reach and an unobstructed ray. A transient point during a step or fall cannot
cancel navigation or admit work merely because that block is in reach.
Storage accepts any visible valid side of its
actual barrel. A courier shows one compact back parcel only while carrying goods;
it remains inside the normal resident's horizontal body envelope.
No duplicated pools, schematic cache or display transport. No schematic IO or future waiting on the gameplay thread.

The store keeps verified immutable placement plans under its IO lock. The
construction runtime keeps only the active orders' derived batches and indexes,
keyed by city and checked against the exact plan instance and batch settings.
Each LRU keeps four recent projects and up to sixteen within the old four-plan
cell budget. Terrain, auxiliary positions and long block states contribute to
that budget. Weight is computed off the gameplay thread. Save, delete and reload
still invalidate the stored instance. Every placement verifies its captured
schematic separately and releases it after use.

A full settlement survey retains the cache hits for that request before it
queues any missing plans. Each miss releases the IO lock before the next
read. Saving or deleting a requested plan invalidates an in-flight survey.
If the compact sources, settlement inputs, plan generation and lifecycle
epoch still match, the survey reuses the prepared street network and its
maintenance cursor. The comparison of full source lists runs off the gameplay
thread.

Construction uses the host's paced schematic overload: at most one accepted
block or indivisible pair every five ticks. Its primary-thread readiness check
requires an arrived, stationary, awake builder for the current order. Unavailable
builders suspend native placement without discarding durable material credit.
Accepted native writes drive the builder's held material, gaze, swing and local
feedback; cosmetic failures cannot invalidate an already accepted write.
The builder remains at one validated exterior stance for the current order through
native completion and acceptance of the next row. The stance excludes the building and exact future
cut/fill columns; the current native block controls gaze and held material, not a new
walking destination. Construction never uses safe-teleport recovery to reach that stance.
Committed batches enqueue neighbour physics for their actual changed cells;
Paper receives both neighbour and client-update flags so unsupported plants
disappear on clients as well as on the server.

## Network authority

Every backend keeps its stable typed `server-id` and the shared SQL configuration.
A city has one immutable home backend and one running writer for that home. Complete
`Settlement` is authoritative in RAM while the backend is running. Ordinary resident
life, carried-food consumption, rest, education, regeneration, assignments and ordinary
native inventory operations replace
only the latest dirty snapshot. Once per second the existing storage executor may
checkpoint one eligible dirty city, with at most one periodic task in flight. The first
deadline is spread over five minutes by the city's UUID; the next deadline is five
minutes after actual checkpoint completion. There is no catch-up batch, and a failed
periodic attempt also waits five minutes before retrying. A synchronous executor
refusal precedes any storage action and leaves the checkpoint eligible. Errors
inside an accepted operation still follow that operation's recovery rules.
Explicit reload and stopping
drain every remaining dirty city. A crash may roll back this
ordinary suffix; revisions are still admitted consecutively in RAM, while file snapshots
may skip intermediate revisions. Founding, directory changes, deletion, captured
construction plans and explicit administrative repair audits retain their existing
disk writes.

New item intents live only in the active RAM journal. Admission preserves the exact
before/after slots, source freshness, permissions, domain validation and existing
operation locks. It performs no receipt/head JSON serialization, full city checkpoint
or forced native inventory save. Immutable construction-buffer proofs may still be read
for transfers that consume those buffers. Native application still checks actual slots; completion
publishes the accepted city in RAM and marks it dirty before retiring the active intent
and its locks. An ordinary NPC withdrawal, return to a physical building, or crop
harvest completes in the same server turn. The next resident sees the new balance
even while a checkpoint is waiting on disk. A stale slot or plot cancels untouched
work. An uncertain native write keeps its receipt for reconciliation.
Completed receipt graphs do not accumulate. Newly consumed ground-item
UUIDs also accumulate in RAM and flush with checkpoints, rather than writing a bucket
for every pickup. Ordinary Minecraft world/player autosave remains unchanged.

The crash contract is deliberately weaker: the latest successful city checkpoint may
precede independently saved native item state. A crash can roll back recent city progress
and create an item discrepancy. There is no per-operation crash replay guarantee for
new RAM intents. Within a running process, partial or uncertain native application still
retains its intent and locks and reconciles the same before/after states; it cannot be
blindly repeated as a fresh operation. JSON byte-size limits apply when checkpointing;
admission still enforces the existing domain bounds. Checkpoint failure retains the
latest RAM state and is reported explicitly.

The city writer streams Gson output through a UTF-8 encoder. The SQL catalogue
size guard counts encoded bytes before admission. File checkpoints retain the
same byte limit, atomic publication, decoding and verification.
Coordinate triples in city files use the same decimal JSON fields in the same order.
The writer sizes its initial byte buffer from route counts and caps that hint at
the file limit. Loading still uses the original Gson reader, including for old files.
Receipts, catalogue rows and captured plans keep their existing codecs.

Historical disk receipts and `inventory-completed/<cityUUID>.json` heads remain readable.
Startup consolidates an acknowledged completed head into the city file before admitting
new work. A completed historical receipt never replays native changes, and a missing
head target is valid only when the city file already covers its revision. Historical
pending intents retain their native persistence/recovery fences until their one-time
completion. New RAM operations never become historical disk intents. Cleanup follows
acknowledged city state so interruption cannot resurrect an old operation or city.
Files still use the existing bounded Core AtomicFileStore; there is no new storage
format or parallel journal. Ordinary NPC transfers publish their RAM revision inline.
For receipts using the storage executor, native success queues RAM completion before
deferring publication to Main. Shutdown drains accepted changes before the final checkpoint.
An unresolved partial RAM intent makes drain fail explicitly; it is not reported as
a clean save. No stopped Main callback is awaited. Do not delete historical heads or receipts to bypass recovery or downgrade
to a binary that cannot read the retained state.

Successful full city writes are counted after file and directory acknowledgement.
The five-minute schedule governs ordinary dirty city checkpoints, while explicit
administrative/structural saves and historical recovery may still write earlier.
An intermediate paid construction row advances on the storage executor from its
own exact PLACING revision and reservation. General buffered updates still cannot
modify construction. The store rejects stale cursors and pending inventory. An
acknowledged progress update replaces the pending checkpoint for that city.
The placer waits for a full save every 64 completed rows, at the end of earthwork
before overlapping schematic cells can replace the terrain, when changing storage
or placing block entities, and on completion. Legacy prepaid orders keep their
old persistence path. Pauses, deferrals and explicit edits still save immediately.
Graceful shutdown and reload drain remaining progress along with ordinary changes.
Ordinary native item operations no longer trigger `BEFORE_NATIVE` checkpoints.
Normal work, construction, resident state and inventory revisions do not read or
write SQL. There is no periodic SQL checkpoint or asynchronous city mirror.

`arc_civs_city` contains only city/home/owner/name/autonomous directory fields, the
last directory revision and its update time. `arc_civs_member.player_id` remains
globally unique for personal-city owners and members. Autonomous villages do not
claim personal membership. Existing personal and autonomous deletion histories
retain UUID fences and the one-time personal founding-reserve rule.

Founding and directory changes use the existing registry lock to validate home,
owner, membership and founding history. Their exact accepted after-city briefly
occupies `pending_snapshot` on that same SQL row. After that transaction commits,
an existing SQL worker writes and acknowledges the local city, then clears the
pending payload under its directory revision fence. Only this complete chain may
report success. Pending payloads recover the same accepted city after interruption;
a newer or different same-revision local file fails closed instead of being
replaced. A settled directory row has `pending_snapshot = NULL`. A missing or
inconsistent acknowledged local file is an error, not a reason to recreate a city
from an old snapshot. Local files without a directory entry are preserved and
rejected rather than automatically registered. Same-revision local retries remain
exact; accepted local revisions advance by one. The SQL revision advances only with a
directory change and may therefore trail the local revision.

Deletion checks the complete expected local city before atomically releasing SQL
membership and retaining the global tombstone. Local tombstones precede file
cleanup. On startup, SQL tombstones reach the local loader before old city files
are considered, so interrupted cleanup cannot resurrect a retired city. Immutable
plans, captured schematics, construction buffers and historical item receipts remain on
the same home filesystem. Only owned local cities reach protection, construction
and resident actors; remote lookups return just a city identity, name and home.

Migration 4 renames the former canonical `snapshot` column to `pending_snapshot`,
preserving its exact current contents until each home writes and acknowledges them
locally. Conditional DDL supports interrupted migration. The old column is removed
from the active schema, so older writers fail instead of restoring the previous
SQL authority. All old writers sharing a schema must stop before this migration;
there is no supported mixed-version or old-binary fallback. Preserve a consistent
pre-cutover backup of SQL, home settlement files and native worlds. A rollback after
new gameplay must first stop all writers and export each current local city and
its directory/deletion state back into a compatible old SQL schema; merely
restoring an old JAR or the pre-cutover database would lose acknowledged progress.

Core's PaperSqlServices still owns the provider lease. Blocking runtime creation,
migration, JDBC and file work run on workers. One admitted directory chain covers
SQL reservation, off-main local acknowledgement and finalization; shutdown drains
that whole chain before releasing SQL. Missing identity/SQL configuration stops
startup. Initialization failures require a restart. After a successful load,
ordinary local city work does not depend on an available SQL connection, while
founding, membership changes, deletion and remote lookups still require it.
`maximum-settlements` remains per home backend.

`/civs` refreshes network membership on every open without background sync. Read
failure shows an inline error and never offers founding from unknown membership.
The remote card shows name and home, with the existing typed Bungee backend request.
SENT means requested, not arrival or teleport to the city. Empty allowed-worlds
keeps a backend view-only. Player-facing progress is read on the home backend.

## Domain

The private v2 catalog accounts for all 14,830 source schematics from 36 styles;
only complete, verified READY families enter the runtime pool. Functional levels
remain 1..3; source levels 4..5 are explicit metadata, never relabelled. Separate
DECORATION entries have maximum level1 and no jobs, beds or production. The
[v2 catalog contract](docs/blueprint-catalog-v2.md) defines exact source/recipe
hashes, shared maximum-level frames, paid source-terrain support, container and
worksite proofs, dining metadata and immutable upgrade-family pinning. The legacy
153 IDs remain available with their original bytes for accepted buildings.

Legacy schematics have one `minecraft:structure_void` primary-hut
marker inside the building; it is the physical control position, not the authored
anchor or visual entrance. A selected block's X/Y/Z is the schematic anchor without
an added height offset. The authored marker is transformed independently from that
anchor and rotation. Clicking a BARREL uses the same selected-block contract as any
other material; it does not align the internal marker to the clicked barrel.
Control-position lookup reads lightweight schematic marker metadata rather than
preparing full placement geometry.
The visible entrance is independent. Confirming a SITE grants one BARREL at that authored marker for free,
without pasting the completed building or charging a barrel as construction material.
The same city commit records its expected prior block in `pendingControls` and protects
the marker before native installation. Recovery accepts that prior block or an existing
BARREL, preserves its inventory, then retires the receipt. The same durable receipt can
prepare up to three entrance cells once: at most one free DIRT support and two AIR
cells. Ordinary terrain and crafted blocks, including lava, may be replaced; bedrock,
TileState/container contents and external protection remain guarded. This preparation
is not a periodic repair. Completed grants never regenerate
on a timer; normal block protection prevents harvesting controls, while external deletion
requires restoring the missing barrel. Members may restore an eligible missing
control barrel on an ACTIVE building; existing control blocks remain protected.
A conflicting block is retained and reported.
The first pioneer arrives after 30s,
then one per 60s while a viewer is nearby; each arrival commits its remaining
receipt before spawning. A restart never grants extra residents or catches up multiple arrivals. At night, residents shelter in their active house when
available and otherwise use the town hall, then enter the native sleeping pose.
After a physically failed night route or its full distance-based walking
timeout, the existing shared safe-recovery budget can move them into a freshly
validated, loaded home position. Preparation time does not spend that timeout;
planner capacity and search/capture budgets cannot trigger this recovery. A blocked
or occupied destination retains the failed attempt for a later pulse. Sleep
arrival grants no work credit, delivery or synthetic footsteps. The pose chooses
a clear direction using the full sleeping body, skin, armour and idle arm motion;
it lifts only the rendered pose above the floor and restores clear original feet
on waking. Support and standing headroom are rechecked during sleep. If the head
is blocked, the shared recovery budget can select a clear spot in the same home
through a clear swept sleeping envelope; without room the low pose is retained
without work or travel. A cramped shelter does not start a sleeping pose.
With movement collisions disabled, a shelter reservation and the final
sleeping pose still account for nearby residents' sleeping bodies and
standing room on waking. The town's reservations are read once per choice,
outside the floor probes and walking loop.
In a compact hall shared by three or more residents the search tries quarter
stances first. After exhausting the only eligible hall it can wait five
seconds before retrying. Movement to an existing reservation, emergency
recovery and checks on sleeping residents continue. A resident must align
with the reserved feet before lying down, including at the centre of a cell.
One support probe checks each loaded chunk once and keeps no native state
after returning.
An unassigned adult with an active home can first appear on a safe public
cell next to that home. An explicit admission point takes priority. The depot
remains the fallback within the same 117-candidate cap. Residents already
present start walks at their current feet.
While the founding hall is a SITE or its first matching construction
is underway, a free adult without an active home can arrive on the ground
just outside it, including after a restart. The
three entrance lanes share the usual limit of 13 loaded heightmap reads.
When sleeping residents fill the first row, the surveyed second row is also
eligible under the same visibility, clearance, occupancy and exit checks.
The starting position and at least one reachable step must both be public.
A viewer who can see the camp keeps a visible admission. This keeps arrivals
off isolated doorway ledges and tree crowns while the first street is unfinished.
Residents already on the camp plot may take a one-way walk out. An active
home or hall undergoing an upgrade retains this exit only when the plot
and entrance are unchanged. Both active and deferred orders count. Local
steps and a handoff to the door navigator recheck the layout before moving.

When watched, free adults can choose different destinations around town,
including the plan board, park, tavern, bakery, library and residential streets.
Before two public destinations open, the same distance tables can point to
spaced stops along completed approaches to the builder's hut, forester,
quarry and farm. These stops must be on the retained grade, away from both
ends and outside building plots. An eligible public destination takes priority.
At departure the resident skips stops that a neighbour is walking to or
visiting. A mask over the shared list marks every entry with the same
landmark, using the town's existing actors without reading blocks.
When all stops are taken the resident can walk along a street and
consider destinations again at a section boundary.
The next walk prefers a different branch. These stops confer no work credit.
An outing keeps its destination across short sections. On arrival the resident
looks towards the landmark and pauses for 2–6.5 seconds before choosing again.
Contact can interrupt the pause to clear a passage. When physical collisions
are disabled, a visible walker following another on level ground can shorten
its stride by up to half. Spacing uses the current pedestrian positions.
At most four passing manoeuvres per frame may check terrain. One of these
can shift a four-edge turn by one block to pass a stationary resident beside
a step. Both ends are preserved. A full crowd bucket, an occupied detour,
a reversal or an unsafe floor leaves the original route intact. Work and
delivery speeds stay unchanged. The worker preparing
retained streets builds at most 12 shared distance tables of 4096 grades each.
Smaller settlements and streets without a retained connection can use a
local direction. A route hint never grants access to a plot or replaces the
live floor and body checks. The local search keeps its 40-cell, 96-edge limit
and uses no global navigation job for sightseeing. A directed walk can cross
an unpaved grass or dirt landing on the exact retained grade of a connected
street. A return to the same section endpoint after a reversal ends that
outing. The other limits are 18 steps without progress and 112 planned steps.
The next short section can be prepared from the previous section's endpoint.
Residents start at individually staggered times. A resident inside
a building can use its exit and continue outdoors.
If a resident stops with only the edge of a foot on a raised block, the walk
can start by stepping down to a reachable floor in the same column.
At a private boundary a departing resident first clears the plot on the
public path before lifting onto a stair. A small drop beside irrigation waits
until the heels have cleared the water and requires a solid landing.
Two failed handoffs without movement end the outing with the usual retry delay.
If a resident retreats a step and the same spot is still blocked on return,
the same delay applies even when the queued route points beyond the crowd.
This compares actual feet only on a rejected step. A clear return keeps the outing.
Residents already inside the shared town hall can move around furniture while idle.
Workers waiting at a required post still return to their workplace entrance.
An idle resident can set up a temporary chair on a free spot. Entrance cells
stay clear and other residents respect the chair even with body collisions disabled.
Walking starts at 0.55 of base speed. On a level street a watched resident
eases into an individual pace between 0.44 and 0.55, with a small variation
per outing. A park outing reduces this factor by 0.04. A street check on any
other route reduces it by 0.025. Changes of grade, short cargo handoffs and clearing a passage keep
the 0.55 factor. Base speed is 0.215 blocks per tick. Productive journeys use
0.8 of that, or 3.44 blocks/second at 20 TPS before the current Trails surface
multiplier. Routes avoid horizontal footprints of foreign buildings and fields.
Each active resident receives one ordinary update every 20 ticks. Updates are
spread over the 16 ticks between the five-tick work handoffs. Small settlements
keep their first four residents a quarter-second apart. Each update reads the
current city and worker before planning or applying equipment. Walks and social
searches share the same budgets across the entire interval.
The two item-search opportunities per interval rotate between occupied
groups, including when several groups have nobody eligible to search.
Waiting foresters within eight blocks of their post can glance towards it while a viewer is present.
The gesture stops when the viewer leaves or a work target takes priority.

An unassigned adult on a watched Auto street round can notice a missing
surface in the floor data already read for walking. The resident must reach
the adjacent cell at the expected height before reporting it. Each network
holds at most one report for 240 ticks. After an ordinary probe advances the
cursor, a report can replace another probe within the same global limit of
eight per tick. The usual survey validates the column, standing position and
cost. A vacant hut still needs a committed assignment before any repair.
Unassigned adults share a bounded five-tick handoff (four actors, existing eight-target
budget per coarse pulse) instead of waiting for the coarse city timer. Successful
local walks without a stop can continue immediately after arrival. If no local step is
available, the resident retries after 2.5–4s.
The walking label requires a ready unblocked route; other unassigned actors use a
neutral label. A withheld navigation frame suspends the walking clock and the
progress watchdog. Waiting for readiness, retrying preparation and waiting
for a clear passage have separate observed states. Only a terminal route
failure reports an unreachable destination. A failed idle handoff resumes
the idle cycle after backoff. An interrupted or failed lesson releases only
the route owned by that lesson. Leisure still grants no work cycle or resource.
An idle collector selects a ground stack only if it fits in the ordinary bag
in full. The existing bounded scan checks the same material, item metadata
and stack size as the ground pickup transaction. The transaction rechecks
each stack against the space left by earlier items in that pickup. The lower
of the native stack limit and the 64-item resident slot limit applies to
both checks. An empty search skips the bag, and reach checks stop at eight
immediate pickup candidates.
Assigned producers retain their 2–6.5s successful rest so asynchronous courier
allocation can validate the same stationary meeting, including the fast farm lane.
Turning reduces accumulated yaw before choosing the shortest bounded turn,
including route corners.
The bounded search between world-work cycles holds the current position instead
of starting an idle trip; food, threats and night shelter still take priority.
Idle/evening campfire visits use existing lit campfires within 24 blocks of the
resident's anchor. Discovery examines at most one loaded chunk per pulse, caches
at most 256 chunks for 120 seconds and invalidates affected chunks on block events.
Six distinct safe standing positions avoid controls, fire and occupied seats;
travel expires after 45 seconds and rest lasts 25–45 seconds. Work, cargo and
night sheltering supersede leisure. No chunks are loaded for discovery.
Two idle residents near a human viewer can stop, face each other and exchange
two to four lines. One packet text display follows the current speaker. Each
turn lasts at least three seconds. The runtime shuffles 72 conversations and
uses the whole pool before repeating. A viewer must stay within 24 blocks of
each participant. Work, hunger, danger or nightfall can end the meeting early.
Idle adults with a nearby viewer can also speak a short line to themselves.
Each has its own delay, skips the previous line, and yields the display to a
conversation or a remark about an item transfer.
The existing viewer pulse also hosts short daytime gestures. Idle remarks use
three UUID-stable pools. Birth and completion stories come from published city
transitions. A shortage is checked again when a conversation starts. Both
the news and the private thank-you cache are transient and capped at 128 entries
each. Only a committed delivery to a named resident can produce a greeting.

Packet residents share a frame-local spatial index. A walker checks at most
nine buckets of six bodies, with four avoidance attempts per frame across all
walkers and a 20-tick retry delay per walker. A sidestep needs safe ground
through the full arc. A narrow passage permits a short wait before normal
travel resumes. This is best-effort separation with no new path search.
Park visits score nearby destinations during ordinary leisure selection.
New catalogue towns reserve two 7 × 12 gardens on either side of the
town hall. A nearly centred door gives a mirrored pair. On a strongly
asymmetric façade each garden follows its own flank, keeping both gardens
inside the civic block without a stray house next to the door. The main walk
meets the cross street eight blocks from the exit. The board faces the exit
with its reading point ten blocks from the door. Through traffic uses a side
avenue. The full width of a road must clear each reserved garden. If either
side or the builder cannot fit, refuse the new grid at that location.

Automatic scouting ranks four rotations of the same hall around its fixed
control point. It checks the hall, the walk to the square and the seven
gate aprons on the detached survey. A manually oriented hall, a bootstrap
and a repeated foundation check keep their selected rotation.

The first development order of a physical V2 catalogue town uses the
catalogue's upgrade envelopes and its proven exterior delivery distances.
CivsPosad tries up to 32 arrangements of streets radiating from the square.
A blocked avenue can bend around an obstruction, while a short residential
branch can stop before it. Each door faces a street across a two-step apron.
The score accounts for level changes, fill at the court and walk distance.
A large catalogue can instead retain the packed rows, trim streets to the
last doors and place the first depot on a flank beyond the hall's reach.
If neither arrangement fits, the original district planner remains available.

CivsPosadWall traces a bounded contour between consecutive gates around
the reserved plots and approaches. The ordinary infrastructure checks also
apply to the rectangular fallback. The journal stores the exact axes, lanes,
lots, passages and wall strips. The height field and the route search are
transient. Accepted orders and paid floors take precedence on reload. Only a
paid construction order can open a street. Plans without posad lanes retain
their previous solver, blueprint identities and infrastructure geometry.

The posad may reserve one 15 × 9 decorative market on the main avenue or
another serving street. Its two stalls share a clear walk. It uses variant 3
of the quarter garden at that exact size and the existing payment and recovery
path. It creates no jobs, inventory or trade offers.

Spare street-facing land can host up to four additional planted plots in a
posad. The prior district grid retains its limits of two per district and
sixteen per town. Each plot keeps upgrade margins, covers 84–1200 square
blocks and has a deterministic, versioned schematic. Long strips
may be five or six blocks wide. The detached planner considers one new garden
alongside an ordinary growth order once the board, hall gardens and a serving
street exist. Its entrance can add only the two final steps. A new garden may
raise ground by up to three blocks or cut up to five. Steeper plots stay open.
The planner checks up to three candidates, rotating them as the town grows.
Previously signed sites keep their existing grade. The normal builder
orders the physical materials and uses the same durable payment, terrain and
recovery rules as other decorations. No periodic survey is scheduled for a park.
Workshops requested by a full store can use vacant frontage, leaving room for
the sixteen homes within the existing limit of 34 ordinary buildings. A refused
request yields to normal work until the layout, terrain or retry window changes.

Existing single-garden plans keep their original plots and routes. They
prefer a board on the other side of a five-wide avenue and can fall back
to a normal plot if both banks are obstructed. When comparing new sites
it checks a five-wide strip four to six blocks ahead of the entrance on the
detached survey. A bank, drop or water where players stand to read the whole
map adds a placement cost without reserving or editing any extra ground.
After the board, first house and core workplaces open, an eligible town can
build its reserved gardens through the normal queue. Each wing has a distinct
plot ID, captured bill and order. The second waits for the first to finish.
A refused attempt leaves ordinary growth eligible on the next turn. Existing
boards and paid plots stay put. The generated garden has a fixed origin and
contains no control marker. Preview, paste and recovery use the same air cells.

For level ground, the decoration bill projects to 9 wood and 142 stone per
wing in closed Auto stock. The pair totals 18 wood and 284 stone compared
with 15 wood and 244 stone for the previous compact acacia park. Road and
grading work depend on the site and are excluded from this comparison.
The change creates no player goods or payouts (0 Vault, 0 tokens, 0 XP).
Contracts, shop transitions and catalogue prices are unchanged.
An adopted town whose old paid board is out of view can also display a small
north-up map and public bulletin on a free part of the hall lawn. It shares
the main scene, costs at most twelve parts inside the same 256-part limit, and
adds no collision, block writes, controls or inventory. Its thumbnail is made
on the layout executor. Only publishing a changed map to a nearby viewer probes
up to two five-block strips of an already loaded lawn.
The same overhead display shows short remarks when a resident arrives with
goods and cannot unload them, or finds their bag full during pickup. A producer
with goods still in their bag can comment on the full barrel once per episode.
Couriers carrying undelivered goods have separate lines. Remarks last 55 ticks
and require a nearby viewer.
All route segments, safe endpoints and collision nudges reject lit campfire
cells touching the resident's body or support. Execution rechecks live heat;
a resident already touching fire may leave it. Fire damage remains active.
Optional resource-pack speech uses a stable voice profile per worker UUID.
Only human viewers within 12 blocks hear ambient speech; sleeping or moving
residents do not speak ambient lines. Per-resident intervals are 15–25 seconds,
with at least three seconds between ambient lines heard by the same viewer. Every intentional click greets its viewer,
independently of the ambient cooldown. Campfire, sleep and actual speech diagnostics are emitted on transitions.
The shared sound pack exposes all four existing clips of each voice profile to
each speech event. Client selection remains random and can repeat a clip; ambient
volume is 0.65 and a deliberate interaction reply remains 0.85. Diagnostics
distinguish the voice event and ambient versus interaction trigger.
One eligible nearby city per pulse fills vacant jobs in one persisted revision,
builders first, one warehouse courier next, producers next, town-hall scribes last. Existing assignments and completed-cycle tokens
are preserved; full jobs and inactive production sites are skipped.

The SITE hall supplies the initial four beds and a depot. A SITE builder hut
has one assignable slot: its builder can construct that same hut first, then
other buildings. Completed builder huts and ordinary town halls have one/two/three
worker slots at levels one/two/three, as foresters and farms do.
A quarry has one worker at every level. Higher levels retain their deeper authored
mine plans and increase generated-output quality. The fixed one-item, six-second
generator/fallback roll is exclusive, checks the selected ore's native tool
requirement, and falls back to cobblestone without rerolling. Actual excavated
blocks retain their vanilla drops. Old excess miners finish ordinary goods
returns under their saved assignment before one durable staffing revision;
critical automatic reassignment cannot bypass that drain.

The Auto quarry inspection shows the assigned miner and their activity on the
same panel as the building state. A crew waiting between orders can see how
much stone the last accepted production review counted and needed. The count
combines the actual stone family holdings used by the allocator. The separate
32-cobblestone shaft support request has no bearing on the displayed target.
Only a complete physical survey with sufficient usable cobblestone qualifies.
The panel describes a past decision for at most one 30-second review period.
Changed holders, external chest coverage, reserve maps, assignments, dispatch
generation or demand inputs hide the figures. Reading the explanation checks
only published data and never requests a survey or opens a native inventory.
Without matching evidence the panel explains when the village places orders.
An active mine can continue working while an upgrade waits in the queue.
The inspection identifies that queue separately from the miner's activity.
Temporary city contention during queue polling preserves any recorded reason
on the order. The stock explanation still requires an eligible idle crew.
Production rules, drops, costs, payouts and balances in every currency stay
unchanged.

Supply allocation can return after reserving crafts and recording unmet
demand when no courier, trip, aging task, production survey or provisioning
request remains. Stock validation and publication still use the same snapshot.
Recipe matching copies its ingredient ledger only for a candidate that needs
it. Bag accounting walks the eligible slots in order. Item quantities, craft
outputs, rewards and payments in each currency remain identical.

When an upgrade interrupts a food trip, the previous choice can name a moved
barrel. Before starting another trip to a saved secondary holder, wait for
its chunk or check that the container still exists. Keep a real side chest.
If the same stale observation names a vanished holder, wait for the usual
food retry. Never replace a pickup already awaiting its receipt. A meal still
requires the same physical transfer and grants no money or premium currency.

Ordinary hall workers are scribes: one observed 60-second work session at the
workplace converts three plain PAPER and one LEATHER into one BOOK. Inputs,
output, cycle token and internal profession point commit in the same receipt.
SAWMILL accepts finite orders from unpaid active construction and operating
supply demand, followed by a small style-specific warehouse stock target.
One staffed active warehouse per city holds at most97 target items across11
kinds; level-two container targets retain their recipe unlock. Existing
warehouse/workshop/bag/cargo stock is counted once. Real demand and its raw
ingredients take priority; an optional batch needs its actual next inputs and
both workshop and destination space. No buffer work issues free materials.
The existing city-wide async supply snapshot allocates one
native-sized recipe batch per carpenter, including real intermediate batches.
Level one unlocks structural woodwork, level two containers and equipment,
and level three advanced workstations. Generic native ingredient tags accept
mixed supported wood species. Each accepted batch has an independent job ID,
frozen exact inputs/output and recipe version; actor pickup and completion
callbacks revalidate that identity after city waits. Courier cargo, carried
ingredients, other accepted batches and exact output slots are reserved once.
Workshop-bound durable ingredients remain available to planning while physical
readiness still requires actual receipt into the barrel and resident bag.
The job intent is transient; existing durable inventory receipts retain exact
resident/cycle/tool changes and native output slots for recovery. Stripping
consumes the carried log and real axe durability in that same receipt. An
upgrading workshop pauses its own production. BLACKSMITH crafts one plain
iron tool with its ordinary ingot/stick recipe; STONEMASON converts four STONE
into four STONE_BRICKS; LIBRARY converts BOOK, FEATHER and INK_SAC into one
WRITABLE_BOOK. All use 60-second observed work, fixed per-cycle
recipes and one/two/three slots. The same receipt consumes inputs, credits output
and commits the cycle and profession point for all processors.
Missing inputs or a full warehouse
retain the completed trip and retry after five seconds, without granting output
or points. Houses have no work slots. Active item-storage warehouses have one/two/three
courier slots. Autoassignment fills one courier before producers. An active Auto
town using physical stock can also fill spare depot slots once ordinary posts
are staffed and every courier there has a trip. A demand left after reservations
must have real stock, a reachable destination and room for the goods. The forecast
grants no cargo. A native inventory change hides the forecast immediately, even
before the next supply pulse. The next ordinary capture checks the newly assigned
couriers. Manual towns still leave extra warehouse slots for explicit assignment.
Legacy stock-only cities
retain hall builders; so do migrated full cities without room for a hut.
Population remains4/8/12 by hall level,12maximum; houses add2/4/6beds. Building
limit16 and native NPC limit48 remain. Completed hall upgrades expand the actual
persisted protection radius by32, including96→128→160 for new default cities.
Visible quarters grow with actual building demand independently of that reserve.
New founding reserves future maximum spacing; existing cities keep their actual
radius and accepted geometry.

Materials pages show8 rows and provide one explicit player supply action plus
an admin/Creative deficit grant. Both subtract existing builder stock and fit physical
slot capacity. Player supply keeps exact plain-slot before/after debit together
with container credits in the RAM journal and locks the source inventory. It does
not force player data persistence for each transfer. Historical disk recovery waits
for an offline source player; unknown slot drift remains a conflict. Initial/reload item changes
wait for local receipt discovery; exact locks are installed and unrelated players
are released before network city loading begins. Local journal failure remains
explicitly blocked instead of being treated as an empty journal. Old receipts
without player debits remain compatible. No full player state is restored or virtual surplus created.

World capture/revalidation shares up to2048 cells across four scans per tick,
yielding after the2ms budget between native calls and rotating the next scan.
A single native call is not preempted. Builder availability is checked before
schematic recovery/capture and again after asynchronous work. Scan completion
logs phase, cell count and elapsed time independently of SQL timings.

Items replace the closed WOOD/STONE/FOOD ledger. One-time founder reserve is
96OAK_LOG,96COBBLESTONE,24BREAD. Legacy remaining stock converts1:1 exactly once
when its old paid construction is complete; legacy snapshots and orders decode
unchanged. Virtual maps contain plain obtainable vanilla materials only; custom
items remain untouched in physical inventory. There is no Vault or token payout.

PHYSICAL is the default and uses only actual native items. Each building's real
27-slot control barrel is its primary warehouse. All CHEST/TRAPPED_CHEST/BARREL
blocks inside its 3D bounds are indexed automatically. A double chest contributes
each eligible 27-slot half once. Existing explicit city registrations remain
compatible. Discovery reads loaded chunk tile entities on geometry registration
and chunk load, updates individual placement/break events, and refreshes affected
building chunks after a paste. Availability and production never rescan world
blocks or chunk tile entities. Unloaded chunks are not loaded for storage.

VIRTUAL is an explicit opt-in with paginated warehouses of1728/3456/5184items by
building level. The control barrel remains the visible input/output for transfers.
An owner or city member with management access may explicitly rebind only a legacy
ACTIVE building's control through its building menu. The authored marker barrel is
installed automatically through the same one-time receipt; upgrade confirmation also
performs this rebind when needed. The old barrel and its inventory are never moved
or cleared; the old container is
automatically registered as an additional warehouse within the 16-container limit.
The city UUID and stocks remain unchanged. SITE buildings and buildings with an
accepted construction cannot be rebound.
PHYSICAL consumes loaded containers only; VIRTUAL consumes its durable maps.
Existing common/building reserves in PHYSICAL are pending delivery, not invisible
spendable materials. Materialization uses the same durable slot receipt, examines
at most 128 containers and changes at most 1024 slots per attempt, preserving any
remainder when full. Control barrels have priority; other containers rotate fairly
even after a full/no-op attempt. Each selected container is read at most once. Opening
a physical warehouse or switching to PHYSICAL attempts it; nearby cities with
pending items get one attempt per service pulse, rotating among eligible cities. Each city waits five seconds between its own background attempts. Mode changes create no items.
Deposit in VIRTUAL moves actual control-barrel cargo to that building's
warehouse; withdrawal moves up to64 items to its barrel, using its own warehouse
then the common initial/legacy reserve. No direct player-inventory automation.

Scribes and the four processors remain observed 60-second work sessions with
real ingredients and outputs. FARM, FORESTER and QUARRY are physical worksites,
not timed item grants: FARM tills real soil, plants and waits for mature crops
before harvesting native drops (1.5 seconds per action). A farmer picks the wheat
up into their own inventory. After walking back to the farm they unload it into
the farm's storage. A full barrel leaves the wheat in their bag for a later trip.
On a farm, a legacy BREAD selection resolves to wheat harvesting. A physical
bakery can process several loaves per observed session. Each loaf consumes
three actual wheat from the baker's bag in the existing inventory transaction.
The batch is bounded by the order, available ingredients and population, up to
16 loaves. See the [production assumptions and limits](docs/economy/bakery-batches-20261212.md).
When a complete bounded field pass finds no harvest or field preparation job, FARM tends an
unripe crop for four seconds. Watering maintains soil moisture and advances any
immature stage by one; optional fertilizer consumes one real bone meal for that
same one-stage advance at any immature stage.
Care requires an actual soil or growth change. Each farmer indexes the whole field in
16-cell slices, including while walking or working, and retains known targets across
receipts. Harvest outranks care, selects a nearby known ripe crop, and reserves its
target against other farmers. New maturity can replace unfinished care until the
resident submits the completed action. A submitted action keeps its original plot
and work cycle until accepted or rejected. Each selected target is rechecked live before the existing
receipt validation. Care cycles through authored plots rather than repeatedly
boosting one plant. Exposed rain suppresses manual watering; supplied fertilizer
can still work, and covered plots may still need watering. Native Auto scenery
uses its paid worksite's supplies for one-stage fertilizer without carried items
or an economic credit. Care has no separate timer or restart catch-up.
Temporary city saves pause work admission without deleting residents' scan cursors,
partial field passes or valid targets. An incomplete field search holds the farmer
in place; waiting for growth requires a completed pass without actionable work.
Care retains field reach, protection and receipt validation; it grants no drops,
profession training or hoe wear. Existing hunger still applies while working.
FORESTER plants near its assigned mill and waits for native growth without bone
meal or a fabricated mature tree. Spruce, jungle and dark oak use supported 2×2
plots; ordinary species use one sapling. The prospective crown avoids buildings,
authored fields, approaches, transit columns and retained terrain roads. Nearby
saplings reserve space for their future crowns too. `StructureGrowEvent` cancels
the entire generated tree if its actual crown reaches one of those columns or
an origin/generated cell is still locked by a native receipt.
Treeless sandy ground can use the same planting action: only SAND or RED_SAND
directly below a selected root may become DIRT, at one carried DIRT per replaced
cell. Existing plantable soil adds no DIRT cost. Soil preparation and saplings
share one paid, replayable native receipt with exact before-images and no item
outputs. Ordinary foresters request and reserve four DIRT per assigned worker
through existing logistics; Auto settlements use the existing physical deficit
allocator. Legacy sapling-only receipts remain valid.
Tree discovery captures diagonal and downward log branches before foliage in
resumable slices of at most 192 work units and two milliseconds, beside the
existing 16 candidate-column probes. A captured tree fits within 2,048 cells,
15 blocks horizontally from its root and 47 blocks above it. Joined trunks are
partitioned by shortest axial-step distance from their grounded roots; equal
distance joins and foreign-root timber stay intact. Ownership work shares the
same resumable budget. Unavailable or oversized connected log captures reject
without mutation. Touching, unavailable or escaping foliage stays native for
normal decay, rather than flooding discovery into every neighbouring tree;
an isolated attributable crown retains its existing collection behavior.
An exhausted, unpaid stance candidate yields to later trees or planting plots;
budget-pending candidates and paid durable jobs are retained. The worksites
debug snapshot exposes forest cursors, capture phase and precise rejection.
Tree probes check the catalog's local field cells at their authored heights
through the inverse building rotation. Both soil and the block above it stay
protected. Only expanded farms add irrigation to this forestry check. A probe
never needs to project a whole field into world coordinates or read more blocks.
`Settlement.forestryJobs` stores one compact state table, relative cell codes and
cursor per mill. A field-local Base64 codec stores three bytes per cell, with
size, coordinate and palette bounds checked before admission; fifteen maximal
crowns with all native vine face states fit the production snapshot limit.
Vines join a capture only when they face its tree or hang from an attached vine
above; they cannot connect discovery to an unrelated vine wall or second tree.
The first native receipt prepays its exact one/four physical replanting saplings
or records the Auto funding contract above. Later receipts remove at most 128
captured cells, clear attached vines and leaves before the trunk, and plant all
reserved roots together at the end. Other mills cannot claim overlapping captured
cells while that durable job exists. Physical drops leave
each actual batch once, so a Silk Touch crown larger than the resident's bag can
be unloaded by the existing courier flow between batches. Auto towns receive no
items and credit their nominal abstract output only at final completion. The
same existing inventory/world journal preserves both modes across restart and
rejects changed cells instead of overwriting later edits. Native Unbreaking wear
applies to physical tools and changed non-air blocks. Capture/receipt tests do not
establish native random-tick growth or client acceptance.
QUARRY advances an authored real shaft across multiple floors. Before excavation,
the miner needs a pickaxe and carried ladders, torches and cobblestone. If any
supply runs out, one storage receipt tops the bag up to 16 ladders, 8 torches and
32 cobblestone before work resumes; it does not alter blocks or mining progress.
Mine plan V2 first completes the 3×3 shaft around its continuous ladder and backing,
preserving the paid landing platforms. Its outer shell is secured before widening;
the old inner walls and gallery ceilings never refill the shaft. One rung ahead
provides a visible working stance, but each landing's seven platforms and first
light are completed before extending the ladder below that floor. It then finishes
each floor's main corridor, left arm and right arm in that order. Fixed torch
positions survive continuation and upgrades. Each mine's nullable `minePlans`
entry stores version 2, its next operation and the legacy cutover ordinal. A legacy
`mineProgress` value remains unchanged for audit: V2 inspects the real world from
its own start, skips satisfied cells and commits the new cursor only with the first
physical item/world receipt. Unknown versions and out-of-plan cursors fail closed.
Deletion removes both maps; an upgrade resets both cursors and reuses satisfied
native work. This is forward migration: a pre-V2 runtime does not understand the
widened geometry and must not resume quarry work against it after a rollback.
Mining secures exposed floor, walls, ceiling and lighting with paid carried supplies
before advancing, and harvests native drops one block per 2-second action. The three
worksites therefore do not mint resources on a timer. The miner can reach visible
blocks up to 4.5 blocks away; collision and line of sight still control each action.
Mining work positions stay inside the authored shaft, transfer and gallery interiors;
a nearby natural cave outside that volume is never a valid stance. Cached work and
actual work arrival enforce the same boundary. The underground work route also
stays in those passages; the outdoor approach to the
upper ladder keeps ordinary city routing. After a failed final approach, the
worksite excludes that stance briefly and selects another supported, visible position
for the same action. Temporary planner congestion, unloaded chunks and player
collisions do not reject a stance; work begins only after real arrival.
If falling blocks refill the authored clearance above the current shaft floor,
the miner physically clears that obstruction before securing the floor. These
recovery actions retain the current shaft step and use the same native drops,
protection, work duration and durable receipt as ordinary excavation.
Item-storage processors physically collect ingredients from their own control barrel
before working. Both work admission and the final receipt require carried ingredients;
output remains in the building store and couriers move it to its current endpoint.
FARM and FORESTER perform work directly at field/tree cells, without a per-cell
return trip. Legacy abstract-stock producers retain their old return trip. The chosen processor output is persisted
per building; a full destination pauses delivery. Farming takes 1.5 seconds per
physical action (3 seconds when hungry), retaining native crop growth and drops.
Without the owner's effective `arccivs.chunkload` permission, residents retire
outside viewer range. With fresh owner permission and a complete set of native
ENTITY_TICKING plugin tickets, the same physical simulation runs without viewers;
there is no elapsed-time catch-up or synthetic crop growth. LuckPerms lookup uses
static/server plus settlement-world context, supports offline owners, defaults
to deny, refreshes every 15 seconds and expires positive answers after 30 seconds.
Chunk admission covers developed buildings, roads, worksites and current resident
travel positions with a one-chunk margin. Surveys can temporarily request terrain
in the city's expansion area. The loader uses existing terrain, admits each
requested footprint in full within a configurable global budget of 2048 chunks,
limits pending loads to four and acquisitions to two per tick, and releases leases
on permission loss, city removal, reload, world unload and shutdown. Core owns
reference-counted native ticket leases. Nearby viewers retain NPC admission priority.
Unchanged demand reuses the ordered ticket plan. A recovery claim already
covered by admitted cities can update just the reference counts. Changes
that affect order, admission or capacity rebuild the plan. Native readiness
checks and failed-release retries keep running on the same schedule.
Each resident pulse builds at most eight admission plans and attempts at most
two spawns across all settlements. Background candidates rotate by town and
worker. At capacity, at most one background slot moves per pulse. A town
can give up a slot if its remaining active share still exceeds the receiving
town's current share. Towns without a slot also get a turn after a production
minute. Once shares settle, idle residents rotate within each town at most
once per minute. Ready local work and visible arrivals can take priority
immediately. Observed residents and pending deliveries keep their slots.

## Warehouse logistics

Orders are derived from local ingredient shortages: one recipe cycle per assigned
worker, less local stock and incoming cargo. Construction orders cover only the
unpaid material remainder, delivered to a builder hut. Builders collect useful batches
from their own huts into real inventory slots; placement consumes only carried items.
After a confirmed empty pickup, the builder waits for new supply evidence,
a bag or assignment change, or a different job. A 30-second fallback covers
unobserved writes. A failed food pickup from an empty holder invalidates that
holder immediately.
A full builder bag can return spare ordinary blocks to its hut to fit the next row.
Starting another builder session with sufficient carried supplies goes directly
to work, including CONSTRUCTING between placement credits. A real deficit still
requires the physical hut pickup. Storage-trip diagnostics distinguish departure
reason and route planning from the committed pickup, including no-op pickups.
A SITE hut can
bootstrap its own construction; neither the target building nor the hall is a
construction buffer. Explicit virtual mode uses the same hut-local scope.
All active buildings can use their own indexed internal containers, excluding other buildings'
controls. SITE and CONSTRUCTING buildings retain control-only local storage. Exact-source
maintenance restores former MineColonies rack cells to empty chests/barrels; it preserves
ordinary decorative bookshelves, player-changed blocks, occupied shelves and PDC data.
The console-only `repair-storage-racks` command compares the exact private legacy/current
schemes without changing accepted construction captures. One city-wide
supply dispatcher captures native holders one 27-slot half/barrel per shared Core budget step.
Only detached stock, capacity, requests, excess, positions and courier tokens enter its bounded
CPU executor. A shared ledger assigns all couriers together: construction first, then waiting
ordinary requests/collection with trip-distance and courier fairness. Source units, destination
partial stacks/empty slots and producer meetings cannot be booked twice. Accepted empty trips
survive unrelated city revisions; relevant native generations and domain inputs fence new
results. Inventory events and journal writes invalidate the affected holders. The dispatcher
coalesces requests for the affected city, including changes to courier availability and chunk
activity. An already known city write defers capture for 250 ms before reading
residents or roads and leaves the admission slot free. A due production review
can still read under an item-only receipt. A write starting during a capture
still invalidates that observation. The dispatcher checks eligibility every five seconds.
An eligible quiet city gets a stock audit
on the 30-second production review interval to detect native writers that bypass events.
Active logistics, failed production reviews and readers that need fresh stock can request an
earlier capture. Physical observations expire after five seconds. Failed trips receive backoff.
Reload/close fence and drain jobs. Physical pickup freshly checks source surplus, demand, bag
room, destination room and actual arrival before the existing durable receipt. Temporary
reservations end only before pickup or at a definitive receipt outcome; unknown commits remain
under recovery authority. Carried cargo remains durable even if its destination becomes full.
Source-to-destination entrances must be within the existing
88-block work-route bound. When the assigned warehouse has no native room for a
requested input, an accepted input request may receive existing producer surplus
directly, including a current paid construction request delivered to its legal
builder hut. Builders still collect those real items from the hut before placement.
Construction may collect any unreserved plain surplus already eligible for ordinary
producer or town-hall collection; ordinary recipe inputs require the producer's advertised output.
The same pickup rechecks current demand, source desired/craft/construction reserves,
native stock, capacity and arrival; closed stock keeps its existing routes.
The backward-compatible `directInput=false` cargo marker
identifies new direct trips. Accepted carried cargo keeps its ownership when demand
or a producer later changes. Downgrading below this support requires every direct
batch to unload normally and every before/after journal containing it to retire;
removing a marker or clearing cargo is not a rollback. Warehouses use their own indexed native containers;
ordinary producer sources and destinations are strictly their control barrels.
Worksite orders include one spare IRON_HOE, IRON_AXE or IRON_PICKAXE per assigned
worker, according to job; FARM requests only its selected seed type.

`CivWorker.cargo` records one material, at most64 items, original source entrance
and stable shipment identity. New cargo is marked `inventoryBacked`; its exact items
occupy the resident's real bag and are reserved against personal consumption/removal.
Legacy cargo materializes in a durable revision before gameplay exposure. Existing full bags
or old unstackable shipments retain overflow in extra persisted native-item slots, visible
on withdrawal-only inventory pages; ordinary pickup/deposit capacity remains 27 bag slots. A pending
old receipt retires first, followed by that migration. Pickup journals source debit,
bag items and cargo together;
the actor waits for that receipt before travelling. Unload journals destination
credit, exact bag debit, cargo removal, one completed cycle and one WAREHOUSE profession point.
An empty courier without another shipment returns beside its assigned warehouse
barrel and waits there; this return is real movement with no cargo or work reward.
Night sheltering still takes priority. Actual dirt paths and provider-recognized
roads have routing cost1, remembered unworn corridors1.5, ordinary ground2.25.
This changes route preference, not speed; Trails owns widening and block wear.
Planning revalidates demand and actual stock at pickup; incoming cargo prevents
duplicate orders, including legacy cargo whose actual destination is now a hut.
Construction destinations are chosen within the current courier's route bound,
so an unreachable staffed hut does not hide another reachable hut.
A pending receipt retains the actor's shipment plan. Shipment recovery preserves
its recorded source and accepted cargo; safe empty-return or night-shelter
recovery changes no shipment state. Missing destinations return to a reachable surviving warehouse
or hall, within the same route bound. Reassignment
does not discard carried goods. Death transfers exact equipment and bag contents to
a saved corpse for five minutes and releases its shipment reservation. The corpse
shows its resident and killer/cause; city members can loot nearby through the same
native item journal. Expiry removes unclaimed contents. Rendering creates no loot
copies, and the body preserves fractional feet height on paths, slabs and stairs.
Corpse presentation searches at most 25 loaded columns, up to 24 blocks below the
saved death height. The existing sleeping-body envelope must fit with native support
under head, torso and legs, and the standing resurrection envelope must be safe.
No safe pose hides presentation without changing the persisted death or its items.
Every action resolves the current pose and exact `diedAt`, so stale body controls
cannot target a later death of the same worker. Auto corpse access requires admin.
An admin-issued tagged paper scroll uses the existing RAM inventory receipt:
validate the exact native player-slot debit, apply it, publish the same worker
identity and remaining belongings in RAM, then retire the receipt. An
untouched debit can abort when the corpse expires or its pose changes; an applied
debit completes the accepted transition on recovery. Admission prefers the accepted
body site through normal loaded-space checks and never moves an existing actor.
Auto control barrels permit nearby ordinary inspection but all inventory mutation
paths require admin; receipt locks still override admin writes. PHYSICAL Auto settlements expose the same indexed control and interior containers
as ordinary physical settlements. Retained closed-mode snapshots keep their
accepted stock semantics until their journalled physical migration completes.
Full destinations keep cargo and retry, and ordinary open containers remain open.

An active tavern has one innkeeper in both ordinary and Auto villages. The innkeeper
serves guests without a production payout or profession XP. Couriers stock the venue
with existing native bread through the common transfer receipts: four per resident,
up to sixty-four. Only Auto support can replenish a genuine native deficit under
its existing supply bounds; ordinary settlements receive no automatic grant.
The keeper's own active route survives a normal unsupported navigation frame,
while initial admission and native pickup/delivery still require grounded, clear
feet. Food pickup queues behind a city save and rechecks its actor and source
before debit. The immutable service ticket follows the fresh pickup into its
receipt, so a cancelled request cannot act as a later visit for the same guest.
Accepted recovery remains independent of current actors, including legacy
receipts without a ticket. Furniture keeps stable source-local IDs and transforms
through the persisted building anchor/rotation in the private JSON registry.
After an innkeeper assignment has been saved, 0.1.94's zero-slot tavern rule cannot
validate that settlement. Replacing the JAR with 0.1.94 alone is not a compatible
rollback of that state.
Monster attacks interrupt work: nearby adult residents assist, while children and
badly injured adults retreat. Combat uses actual carried weapons and native monster
damage events; neither NPC combat nor corpse rendering grants currency or player XP.

Known authored Auto farms and quarries also run native scenery work through typed
world receipts, separately from their economic session. Subactions conserve the
worker token, stock, inventory and skills; only observed WORKING time followed by
the ordinary real depot arrival can earn the existing abstract payout. Exact Auto
worksite cells are read-only for normal players, with administrator RW and natural
authored crop growth outside transient receipt locks. See
[the native-work contract](docs/autonomous-native-work-090.md).

Couriers can intercept moving source residents through a bounded ephemeral route
target. The producer keeps its work and movement; the actual encounter and surplus
are rechecked before sealing the immutable item transfer.

All item movement uses exact native slot before/after receipts in the active RAM
journal. Synchronous planning
freezes source membership, then only native containers changed by the exact receipt
stay locked through journal retirement. Unaffected containers remain open and
interactive. Explicit transfers close affected viewers; NPC/background transfers
use open containers immediately and keep their views open, with only receipt
containers' item edits briefly fenced until retirement. A source player's inventory remains locked
through its item receipt. It checks all
changed slots before any writes; only known before/after states may finish a pending
operation. Drift is an explicit conflict. The RAM city revision advances after native
application; only an exact same-revision retry is accepted. Unknown outcomes retain the
active intent and freeze affected mutations until reconciliation. Historical disk
receipts also support restart recovery. New operations rely on the staggered city
checkpoint and independent native autosave, with the accepted crash discrepancy described
above. No blind repeat after an unknown result within the running process.

Construction starts without requiring the complete material list. New orders split the
immutable captured before/after plan into deterministic horizontal rows of at most16
adjacent cells with identical historical material keys. Free water does not
change saved row boundaries: water blocks, waterlogging and cauldron filling no
longer require water buckets, while the underlying block/cauldron still does.
Old unpaid water requests are recalculated; paid reservations are not refunded.
One observed builder
session adds at most 64 existing rows after two seconds of work. Concurrent
builders add once-only durable credit, bounded by remaining rows and 768 total rows;
one placer still charges and installs each row serially. Durable work credit
preserves the remaining authorization across pause/restart; it does
not change row indices or charge already paid rows again. Only that row's exact obtainable items are debited, in the existing
inventory receipt together with the READY→PLACING transition and `reservedBatch`.
Missing items persist WAITING_MATERIALS without any debit. A service pulse can check another waiting city while the previous city waits for its next material check. Open warehouse viewers do not defer it. Adding
the required items resumes automatically. `materials` holds the unpaid remainder.
The store and placer each keep four recent plans and can fit up to 16 smaller
plans in the same weighted budget. Every row still checks the capture file
against the committed digest, the current order, reservation and world. Only
the identical immutable plan and source snapshot may reuse a previously
verified rotation. The placer holds weak references to both snapshots for
the lifetime of that prepared order. Collection or eviction causes a fresh
transform and full cell verification. If storage refuses a progress
commit after a successful paste, the placer closes its write permission and
retains the slot to retry only that commit.
Paid rows retain their reservation across pause and in-process retry; restart resumes
the latest checkpoint, subject to the same accepted crash rollback. Completing the row
clears its reservation and advances within the bounded
session while credit remains; the next trip is required when that credit ends. Legacy
orders with null payment state retain their already-paid 256-cell tile algorithm.
New SITE plans and accepted upgrades share a persistent queue. One project per city runs at a time.
The builder takes the first available project. A missing batch, denied site or unavailable route can yield
to another project after the current world operation and inventory receipt have settled. The city saves
the deferred order with its original capture, progress and payment. Resumption revalidates the same row.
Builders exclude giant mushroom caps and stems when choosing where to stand.
If a builder already on a cap exhausts the route to work or storage for the active
order, it can lower itself over the lip to an adjacent safe column using the
existing rope movement. This check runs only on a terminal no-path result.
The unique marker cell is omitted from new paste plans.
Matching ordinary blocks need no replacement. Core's provider-owned paste
splits new placement around the control into at most six crops, applied sequentially
in one batch while preserving the barrel and its inventory. Accepted completion
advances the plan, and callback fencing includes the order and expected cursor, not
only the UUID. Revalidation checks only the batch about to be placed: current order
identity, loaded chunks/borders, Lands authority, bedrock and nonempty containers.
It does not compare future cells to their originally captured world preimage or keep
extra per-cell world snapshots. The immutable captured schematic remains tied to the
accepted plan, but owners and members may alter its cells at every construction phase.
Rows covered by the saved cursor are left alone, including player changes.
After a crash the placer can replay up to 63 accepted ordinary rows plus the
interrupted row. It rechecks the plan and the world, so ordinary blocks edited
since the checkpoint may be replaced. A saved PLACING reservation already
contains the debit. An older READY snapshot restores the bill and the builder's
bag together, then charges each replayed row from that restored balance. A
matching block alone cannot prove payment. As before, independent Minecraft
autosaves can lag the saved cursor and leave missing blocks or a mismatch with
external inventory. Construction continues from the recorded row and leaves
the earlier footprint alone. Occupied containers and protected cells still stop
an unsafe paste. The cost, coin payout and premium-currency payout do not change.

Paired and multi-block cells such as doors, beds and double blocks are applied as
one native placement unit, so a batch cannot leave only half of a pair. Finished
buildings retain native physics; only the active placement and exact item-receipt
cells are fenced while their operation is in progress, and receipt cells stay locked
through commit. After a successful batch, neighbor physics is issued for exact
changed plan cells, including updates needed by vines beside removed logs. Cosmetic
shape repair is limited to exact-source fences, panes and walls; it skips AIR and
replacement blocks and never rebuilds a removed or remodeled structure.

World placement validates ownership, loaded chunks, borders, Lands, building boxes
and foreign controlpoints. It preserves nonempty inventories and registered storage.
Owners and members may place and break blocks inside their buildings, SITE plans and
accepted upgrades at every construction phase, with normal drops. Existing control
barrels remain protected (eligible missing ACTIVE controls may be restored), and exact
live receipt cells remain locked. Stranger, environmental and other-plugin
schematic guards remain active; owner/member editing does not bypass Lands, bedrock,
nonempty-container or construction identity checks. Native control inventory remains
accessible to members.
Personal cyan boundary cues use Core packet displays within24blocks of an edge,
with at most60parts per viewer and no perimeter/world scans.
The same owner and settlement pulse maintain three-line RU/EN holograms above the
saved control barrels: building name, current level and construction state or
assigned worker count. Only the nearest four controls within16blocks are shown;
labels respect terrain occlusion and never use the paste origin or a future upgrade
marker. State changes update existing packet handles. Leaving, deletion, reload and
shutdown retire them with the existing scene; no physical entities or world scan.

SITE plans may be placed while another building is under construction. The
builder takes the first eligible project in the city's saved queue. A project
waiting for materials, a usable site or access stays queued with its reason.
If the blocked project has already started, the city retains its order ID,
captured plan, completed rows and payments. The next eligible project can
proceed once any outstanding write is settled. Its captured earthworks must
preserve the other order's blocks and walking route, including shared roads.
Resuming uses the same order, including after a restart. Duplicate requests keep
the existing queue entry.
Each service pulse offers queued construction the shared world budget first.
A city waiting to retry its queue head keeps its place. Other cities can use
available capacity for construction, access repairs or new development.
After a queued SITE has waited 30 seconds for pending road grades, its next
turn may attempt ordinary admission without finishing the grade backlog first.
The inventory journal, in-flight work, network publication and live site checks
still gate admission. Repeated geometry failures back off for up to a minute,
including when temporary world contention occurs between attempts.
Before SITE, a reserved parcel can be waiting on the same road pass. After
30 seconds the current repair can finish, then a new grade check yields to
that reservation. A stale network permits a new survey only. Admission checks
the published network again before committing the design. A same-type fallback
within this survey keeps the original turn. A changed plan invalidates it.

Building and city removal first persist a deletion intent in the city snapshot.
The service loads only the exact control chunks asynchronously, then revalidates
registered controls and Lands access on the main thread. Only BARREL controls are
removed; native contents are dropped with metadata, and the free barrel itself is
not granted as an item. Already absent/replaced controls are preserved on retry.
Final city deletion retains the existing tombstone contract; removing a queued or
active building clears its corresponding task and lets the next job proceed.
World blocks and dropped entities retain native save durability; this is not a
second escrow or a cross-system atomic transaction.

## UI

/civs (alias /city) opens the city overview. Its **Управление поселением** submenu
contains storage, development, members and owner-only deletion. Founding and building
screens remain separate. **Гайд** holds the explanatory boundary, sleep and placement
instructions, keeping overview focused on state and actions. Right-clicking a building
control opens that building: level, work assignments, output choice, materials and
its native barrel by default (paginated warehouse only in VIRTUAL). Worker and
building views show the resolved current work or blocking reason. **Очередь** lists
the active job and waiting plans; ordinary building/plan removal has a confirmation.
Selection and
confirmation revalidate current city revision and authority; async callbacks
cannot open a stale preview. Core panels keep stock and its warnings legible
against the world. Stock pages reuse one capture until the player refreshes.
Blank-font mode keeps native text without decorative glyphs. Menus use plain
untrusted placeholders and RU/EN locale resources. Admin status/recovery
is permission gated. Suggestions reflect the exact argument only.
**Деревни** and `/city villages` list local autonomous villages for public visits.
Selecting a destination travels to a safe point beside its town hall;
personal membership and management context stay unchanged. The travel owner
revalidates the live destination and native landing after asynchronous chunk
loading. Deleted villages and unsafe or unavailable landings report a failure
in the same list; visiting never grants management rights.
Founding failures lead with a DANGER heading and concrete reason above the style
table, preserve the draft and offer a working retry. Runtime DOWN is shown as an
explicit storage failure rather than indefinite loading. Diagnostics use Core
StructuredDebugLine/ArcLogging for source-owned callback and operation boundaries,
with bounded sanitized input, correlation IDs, outcomes and exception stacks;
they do not claim visibility into packets discarded inside Core.

Founding and new-building forms start a service-owned ground selection and close
the dialog before reading any aim target. A persistent action-bar instruction
refreshes every 20 ticks. The primary-hut marker is the unique inside-building
`structure_void` cell in the curated schematic; it is separate from the visible
entrance and authored anchor. Right-clicking a block starts the preview and sets the
schematic anchor to that block's X/Y/Z. The internal control is calculated independently
from the transformed marker. Confirmation installs a free BARREL there; selecting an
already placed BARREL has no special coordinate semantics. There is no second aiming ray after the click. Shift +
right-click, menu reopen, logout, world change, expiry,
reload and shutdown retire the selection. Its identity fences asynchronous
blueprint completion; a rejected location preserves the draft for the next click.
Ground targeting uses the player's actual eye location and look direction (including
pitch), with a 12-block ray and ordinary block occlusion. Ground selection neither
captures world blocks nor writes stock or city state.

After a successful ground click, prepared placement uses Core `PaperActionPanels` through
`CivsPlacementControls`. The main page offers confirm, anchor movement, both
quarter-turn rotations, optional details and cancellation. Movement has a separate
page of six one-block nudges, Done and Cancel; a ground right-click relocates the
whole preview. The green marker identifies the inside-building control coordinate;
cyan marks the separate visual entrance and the light-blue frame shows the ground
destination. Upgrades preserve the existing entrance and rotation.
Both control pages face the selected anchor, not the internal control: normal controls
from 2.6 blocks and 0.1 blocks below eye level, move controls from three. A compact two-column grid uses 1.6-block
buttons, 1.7-block column spacing, 0.75 label scale and one centered status. Movement
controls sit slightly higher to keep terrain picking clear below them. Core still owns
obstacle avoidance, reach checks and hit testing; no separate positioning engine is used.
Chat feedback is colored by outcome (green success, yellow warning, red rejection,
blue guidance); ordinary dialog prose retains its existing palette.

Placement selection immediately shows nearby saved building outlines, before a new
candidate is ready. It considers footprints no more than 32 horizontal blocks from the
player and 16 vertical blocks from the footprint entrance, and caps total neighboring-building
geometry at 128 parts. Candidate overlaps are red; an ACTIVE building does not conflict with its
own upgrade. This total geometry cap is separate from the shared per-tick display
spawn budget.

`CivsService` keeps the last valid preview until an asynchronous replacement is
ready, blocks confirmation during that load and fences obsolete completions.
Every accepted replacement receives a fresh context identity. Final authority,
world validation, captured schematic bytes and durable reservation remain in the
service/world owners. Dialogs suppress the panel only while actually open; they
do not own movement or confirmation. No physical blocks change for previews.

## Delivery

Build and focused domain/platform/recovery checks, consumer/package checks,
then production deployment and full native player journey. Lab/production
fixtures must preserve existing users and have an explicit cleanup record.

## Migration and recovery visibility

Ordinary in-flight city saves leave menus available. Mutating player actions wait
for the city's current write and re-read membership, online status, distance and
operation-specific state before executing; no stale snapshot is replayed. Waiting
actions resume before new NPC work on the owning server tick. Unknown writes and
actual recovery retain their hard barriers. Administrative reload still requires
all writes and placements to drain.

All loaded inventory receipts acquire native container locks before the service
publishes readiness. Recovery may process one receipt per pulse, but players
cannot alter later receipts' before/after slots while they wait. A known directory
rejection preserves the founding preview; an unknown commit result freezes
changes until canonical reload.

A migrated city already containing sixteen buildings and no builder hut retains
one builder assignment in its active hall. This narrowly avoids an irreversible
bootstrap deadlock in old full cities. New city placement reserves a hut slot,
so the compatibility condition is unreachable through the new normal flow.

Creative profession-tool requests can issue one plain requested iron tool directly into the resident's main hand without a player stack. Existing held equipment moves into a real free bag slot. Survival still transfers the cheapest matching native player item; repeated requests recheck the equipped tool after the durable inventory receipt.

Transient schematic WORLD_UNAVAILABLE/chunk-unloaded failures preserve the current paid row and retry no sooner than five seconds later, only when its destination entrance is loaded. They do not become permanent generic placement failures. Pre-upgrade generic paused rows receive one guarded recovery attempt per load; a repeated permanent error stays paused. Native world protection and nonempty-container checks remain mandatory.

## Constructed medieval layout and Mine V5

`CivsSettlementLayout` and `CivsAutonomousTerraform` provide the shared detached
placement and grading rules. `CivAutonomy.plan` optionally persists the currently
needed ordinary profile: stable building IDs, exact anchors, rotations and entrances,
maximum upgrade/work-field envelopes, graded routes, walls and directed gates.
These reservations are not SITE records, stock, work slots or paid receipts. Old
cities without the optional field retain their existing state; invalid or obsolete
unpaid intent is ignored without quarantining accepted construction or production.

Full-plan preparation pins existing buildings and verified retained routes. It
reserves larger missing envelopes first, while ordinary construction/research
priority remains with `CivsAutonomy`. The same terrain eligibility runs before the
64-candidate shortlist, so nearby water cannot hide farther usable parcels. Until
infrastructure has been accepted, a bounded dry grid separator surrounds the
connected interior parcels and routes. New houses, civic buildings and workshops
stay in the core; farms, foresters and quarries use canonical exterior placement.
Its gates coincide with real exterior-road
crossings. The result is packed into the existing wall/gate rectangles; water,
occupied footprints and unsafe grades are not made buildable. An accepted legacy
infrastructure frame remains pinned. Adoption requires a complete perimeter, no
rejected infrastructure pieces and at most 192 infrastructure pieces alongside
the reserved ordinary sites. The unchanged city codec also admits a measured native
171-piece plan and a padded 192-piece mature town with 28 residents.

The separator first tries the unchanged ordinary core. An unfortified frame with
no inner boundary seeds may retry once after an exact `no-dry-perimeter` refusal,
using eight extra columns on each side, clamped to the captured surface and the
city/province bounds. This changes only the separator canvas: ordinary plots,
routes and frame width stay pinned. Both attempts share the same 50-million-work
cut budget. Fortified frames, boundary-seeded routes and other failures retain
their original refusal; all terrain, gate and infrastructure limits still apply.

Infrastructure approach height prefers retained accepted transit, then exact
transit in generated pieces that have already passed admission, then a preserved
road. An unowned natural approach may be graded to within one step of the piece
edge, using the existing terraform cut/fill limit. Its chosen grade still requires
the ordinary native terraform, support, route and paid commit proofs. A proposed
route alone supplies no built-road proof. Loaded, protected, occupied and wall
checks remain in force. Separator clearance preserves actual loaded dirt-path
shoulders within one column of a retained route, at its native surface and within
one step of the recorded floor, using the same predicate as infrastructure.

Automatic founding ranks the surrounding terrain and proves the actual town-hall
foundation and full native schematic volume. It reserves only that verified hall;
future ordinary goals prove their own sites when needed. The maximum 34-site
profile is a planning capacity, not a prerequisite for admitting a new village.
Population, construction payment and native protection rules remain unchanged.
Diagnostic terrain exports survey water depth in the same core/current-gate/
retained-gate domain as the runtime planner.

For incremental physical development up to eighteen samples on the existing terrain
snapshot select a central avenue, the two wings of a square or a gentle hillside
terrace. Test up to 24 frontages per building (40 compact offsets for the map)
and at most eight direct routes before ordinary frontage search. Align the
garden and board at the shared crossing height. If all three approach samples
agree on a drop or rise of at least four blocks, keep the first three rows
flat and use two or three steps before the square. A later branch respects
both the accepted crossing and the first street's outer corner. Only the
compact civic wings at that level may fill their whole footprint up to four
blocks deep. A longer avenue allows a single uninterrupted flight outside
the court. No template can move a paid building or choose a new route
for an accepted order. The older complete 34-site forecast keeps its original
search order because unfinished orders can depend on that geometry.
Each immutable layout frame shares a single interior flood fill across its plots.

On a complete founding survey, a steep or protected future wall can wait when
the hall, hut and optional garden already fit. Retain the checked street and mark
the unbuilt perimeter as deferred. The first forester and quarry can then reuse
that frame before the hall becomes active. Their entrance routes, paid plots,
wall exclusions and native permissions still have to pass. When a new branch
is redirected through a gate, its unaccepted target stays a draft during route
search. This keeps the full three-lane stair check beside the hall and on turns.
An unpaid gate connection must also retain the surveyed heights of paid
shoulders, including the final approach to the entrance. During placement a
single snow layer on an authorised unfinished bed may be cleared after the
entire row passes validation. A read-only recovery probe never removes snow.
Thicker snow, existing stairs and neighboring blocks retain their protection.

The fallback places civic plots facing straight segments of retained streets inside the core,
with the entire upgrade envelope and three-block street corridor reserved. The
frontage preference survives terrain-option sorting. A facing plot connects with
a short graded segment (at most eight edges) to an exact existing route prefix;
the existing bounded terrain solver and native capture remain authoritative.
Each newly planned route becomes available to later mixed plots. The ideal street
sketch remains a fallback where no usable frontage exists, and bounded inner-yard
infill faces a nearby real street when one is available. Resource workplaces stay
outside the core. Accepted buildings, routes and adopted plans never move as a
side effect of this preference; an old city with no adopted plan has no full-plan
infrastructure bill.
For new parcels, a uniform retained road height intersecting the entrance apron
can supply one additional terrace level alongside the three ordinary levels.
Conflicting grades add no level; fixed placements and the existing terrain,
cut/fill, route-reach and 64-option limits remain authoritative.
Automatic founding validates the entire native schematic volume after the manual
foundation journal, before its ordinary founding admission. The journal covers changed
terrain and cannot authorize replacing preserved non-natural support blocks.
A read-only terrain refusal may try one hall terrace four blocks higher with
the same identity and horizontal position; foundation and volume
proofs run again. Failed final founding never retries a different height, and
its fresh native capture remains authoritative for placement.
When a wider core puts the ordinary exterior flank beyond the unchanged work
reach, a closer frontage is considered under the same wall, apron and envelope
guards. A small worksite must leave a feasible broad farm bay available.
If an active exterior worksite has deferred an unbuilt compact ring with one
gate, the first farm also samples bays 44 and 52 blocks to either side of the
depot axis. The candidate must still fit its final envelope and pass the same
grade, reach, routing and native checks. The extra positions share the original
64-option limit. Each search indexes protected columns and street shoulders
once and tests a plot's upgrade envelope in one pass. The flood fill preserves
X-major order. No terrain decision is cached across searches.

The board and runtime consume this same persisted geometry. If a storage
request arrives while the next ordinary parcel already has an adopted route,
the village attempts that single eligible parcel first and retains the workshop
request. If an already deferred perimeter fails its infrastructure check again,
the planner tests whether the parcel can use the paid approaches before trying
speculative wider rings. A later perimeter recovery still needs independent proof.
The first quarry can follow an active forester while the automatic founding hall
is still waiting for stone. Only the controlled level-one hall may remain a SITE.
The complete survey and the retained paid gate crossing still have to qualify,
and the perimeter stays unbuilt. Quarry planning, queue retries and unpaid
replacement use the adopted gate opening and keep its side supports clear.
If a farm or forester must move before any perimeter work is accepted,
its replacement road favours the planned opening. Crossing a proposed wall
or post costs the equivalent of 64 ordinary flat steps in the same search.
A blocked exit or a long detour can justify revising that unpaid outline.
The 64 candidate limit, native survey and paid approach checks still apply.
An earlier road through a deferred gate keeps its approved geometry.
Reserved SITE admission and later activation retain the adopted route and upgrade envelope while
refreshing native before-images. Infrastructure reads the adopted walls, gates and
roads, and retains accepted pieces unchanged. A failed full-plan attempt backs off;
ordinary single-site growth remains available during that backoff. A compact
village with no saved plan may also use this path after a current, typed refusal
of its prospective infrastructure. Only that unadopted forecast is deferred:
each real building still passes ordinary terrain, route, native capture and queue
admission, and a strict forecast is retried after the bounded backoff. Other
forecast errors and adopted plans keep their existing admission rules. When optional
layout planning precedes an existing active building upgrade, its failure also
defers that unchanged layout check so the upgrade can retain ordinary priority.
Required plans for new parcels keep their admission rules. Paid work and
production never depend on completing a distant reservation. Unadopted candidates
are diagnostics only and are not drawn as an accepted future village.
For paid civic growth, an exhausted wider dry-perimeter calculation may reuse an
earlier geometric refusal through the existing guarded parcel fallback. Exhausting
the budget alone grants no such authority; native parcel and route admission remain required.
A checked ordinary forecast from an earlier width also survives that same later
budget failure, preserving its deferred boundary, existing buildings and paid approaches.

After an exact site refusal, ordinary growth first tries the other unpaid adopted
plots of the same type in their saved order, under the same request and layout
identity. Other errors stop that attempt. These alternatives keep their existing
IDs, geometry, native validation and paid construction; no plan reorder is saved.
An autonomous city may then recover an infeasible reservation for its next missing
ordinary level-one building. Already admitted buildings and
paid work remain fixed. Ordinary guarded placement searches a detached
plan-null shadow; native identity checks still use the actual city. One returned
building and its exact route seed a complete 34-site forecast. Only a successful full
proof may atomically replace the future plan, after rechecking the original plan,
actual buildings and absence of construction, queued work or pending controls.
The current workers, items, settings and unrelated state survive that write.
Failure preserves the original plan and uses the existing retry delay. Recovery
neither persists the shadow nor refounds the city, grants supplies, moves actual
buildings or writes world blocks; normal construction repeats native validation.
After a geometric full-forecast refusal or an exhausted dry-perimeter forecast,
the next scheduled recovery considers
the next fully native-proved choice in the same bounded search order. Earlier
choices are proved again and consume the same 64-attempt quota before being
skipped. One full forecast per retry and its existing delay remain unchanged.
This continuation belongs only to the captured owner and actual layout; it is
cleared on context changes, successful adoption or an exhausted sweep.

Local physics, plant growth, fluid ticks and routine work still invalidate
navigation and worksite observations. They leave the five-minute negative
site-search cache alone. Accepted player placement, removal, bucket use and
fertilization can wake an affected search early, as can piston movement,
fire damage, explosions and tree growth. The ordinary admission delay still
applies. Each new attempt repeats its native checks.

Recovery first considers the unpaid plot's exact horizontal footprint, rotation and
schematic family at the ordinary offered terrace heights. These alternatives
consume the same 64-candidate quota. A proved terrace preserves the other unpaid
plots and routes, replacing only that plot and its route before the one complete
forecast; the old and raised vertical envelopes are never combined. A relocated
exterior worksite can retain that full plan when its proved future envelope and
route are compatible with the remaining plots, walls, gates and route grades.
Other candidates retain the detached full-layout search. Planned routes may guide route
selection, but native terraform proof is drafted against the actual city and its
actual infrastructure; unpaid roads never become preserved world columns.
Accepted native routes take priority over future route intent.
Ordinary route preparation may preserve an actual dirt-path shoulder within one
column and one floor of its paid route. It requires a loaded, uncovered native
surface and an exactly matching requested floor outside the building pad. This
leaves the whole column unchanged and keeps native support, headroom and authority
checks; future route hints alone cannot authorize the actual capture.
Optional route shoulders leave columns reserved by another unpaid route untouched.
The required centreline, building pad and apron are still drafted and checked at
their exact grades; a conflict there rejects the candidate. Every emitted column
still receives the ordinary strict native proof and paid construction receipt.
After rechecking an earthworks journal and every authored route column, native
access proof supplies that route as the existing A* corridor preference. Fresh
collision, support, headroom and control checks remain authoritative, and an
incomplete movement segment still fails building-access proof. Searches without
an earthworks route retain their ordinary behaviour and limits.

Infrastructure is encoded as bounded entity-free Sponge v3, decoded by the existing
Core schematic provider, and built through ordinary immutable plans and payment
receipts. It has no control barrel, housing, storage or work slots. Player construction
menus do not expose these internal pieces. ROAD/GATE carry explicit transit columns;
native collision, support, headroom and protection remain authoritative. A verified
retained road spine can remain skipped barrier columns inside a new rectangular
extension order: its blocks and grade are not rewritten or credited. Unknown
nonnatural columns are excluded; failed native retained support never creates a
bridge. New ROAD work paves only the exact centreline, including its graded stairs
and full turning landings. The canonical three-block earthworks corridor stays
walkable, with unpaved shoulders. Accepted ROAD/GATE rectangles are never narrowed
or repartitioned. This release does not schedule later widening. A stair's neighbour-derived
corner shape may change during construction; revalidation ignores only that property,
while preserving material, orientation, half, waterlogged and protection checks.

An idle Auto builder can maintain an accepted approach through native receipts,
with no drops or profession training. Legacy closed-stock upkeep consumes one
STONE. Physical upkeep consumes one COBBLESTONE per changed column, plus one
per new support block. Before and after this change there are no payments or
rewards in money or premium currency. Besides a bounded rising-turn correction, upkeep
can lower a straight hump of at most nine raised columns and three blocks in
height between equal-level approaches. Every disjoint correction is validated
against the immutable original journal. Compatible owners sharing the complete
same-grade section receive their overrides atomically in the first receipt;
rollback restores their exact previous overrides. Different-grade crossings,
authored ROAD transit and building envelopes remain protected. A bounded native
preflight checks the final cut, support, headroom and permissions. Every changed
column requires an exact before/after image in the receipt. Only natural ground
and a verified old pavement state at its original road height may be cleared.
This preflight never supplies navigation arrival, work credit or free world writes.

On physical roads, retiring a straight three-wide crest or moving a short
climb onto its old landing uses one receipt for both edges and the whole run.
The retained walks determine the three lanes, including on a descent. The
worker can approach the unfinished end of a partially paid run. Already
finished columns have no edits or charge. Spare builders waiting for delivery
skip paving a bed already scheduled for removal. A blocked cut keeps the old
finishing jobs available during ordinary upkeep. Missing witnesses on a shared edge
cannot turn the other lanes into independent cuts. The individual records
remain available to recover older single-column receipts. The native check
walks all three lanes in both directions using only the actual edits and
existing supports. An unavailable chunk, including a finished wing, delays
recovery. No visit to the live world is needed to group the retained targets.

A single builder must cover the whole road receipt. The affordability check
combines one usable builder bag with observed stores, real cargo and supplies
that workers can release after their own work reserve. The private stock of
a courier cannot fund a project. An incomplete observation cannot establish
a shortage. A spare builder can finish an already adopted, partly cut crest
or a signed crossing during a material wait only from carried surplus after
the full outstanding construction bill. Keep a second builder on the order.
Recheck the order, batch, entire site and workers before work and on replay.

Background observation leaves a viable grade at the head of the queue.
Until a builder selects it, observation can retry after 100 ticks or after
a network change. Builder selection, payment and recovery still read the
live blocks. A selected worker denied a turn in the shared eight-probe budget
can finish that check in the background, including while a plot waits.
The retry uses the same budget and cannot select a new job. This keeps
infrequent builders from losing every turn to the 40-tick queue expiry.
Old pavement ownership is resolved within the current check only if a
support or clearance actually needs that evidence.

A sleeping builder with an unchanged idle assignment, order and store skips
new road searches. An already selected column is reconsidered on the first
eligible update after 30 real seconds, even if daylight is frozen. A pending
transfer or the shared probe budget can postpone that check. Work on the same
target retains progress. A changed assignment, queue, store or daylight phase
uses ordinary planning immediately. Revalidate before payment as usual.

On physical roads the retained-plan executor groups stairs across the road.
Three lanes require three adjacent stairs at one height, with a matching
straight shape and facing. A pre-existing approach flush against its own
building can have two lanes only where its actual footprint occupies the
third. A missing witness or protected block cannot reduce the required width.
The builder checks the entire row, stands outside it and pays only for the
unfinished columns. Full rows share one receipt. Recovery still accepts older
single-column receipts, and verifies the retained network for new rows.
An optional change to the height of a signed flat section fits in one receipt
for at most eight measured rows. Lowering includes both three-wide transitions.
Keep clear landings at both ends. Never lower a single path block behind a
crest where a player would face a 17/16 step. Apply each lane in order so the
other two remain open. Longer optional changes leave the existing grade alone.
The charge for a descent is one cobblestone per finished column including
both lips, with no charge for the removed cover. A lift also pays for bedding.
Prior one-column and first-row receipts keep their own width, debit and replay.

Only these whole-section changes need an extra durable grade receipt. Check
the affected blocks and any debited builder slots on disk before accepting
the payment. Save the exact before-city and intent before the first block.
After the native writes, check the affected chunks again before publishing
the new walk and retiring the receipt. The two passes each save at most one
loaded holder per tick. Ordinary surface maintenance keeps its RAM checkpoint.

On a new, reserved physical street the builder finishes level lanes as dirt
paths in the existing cut/fill pass. The three lanes at a junction stay open
across the whole entry, including side lanes reserved for later streets. Only
the outside edge gets a curb. At a later straight noticeboard entrance the
worker opens the three signed curb blocks together, leaving the barrel,
its supports and both outer corners intact. Require the current board to
face the hall on a level extension of the street. The cost is unchanged
at one cobblestone for each missing lane, up to three in one visit.
A complete new flight on dry ground can use
the same temporary path beneath all three treads. The builder signs the
exact set of planned stair positions before saving the initial order. The
lower landing then meets a temporary step of one block. An existing order,
a deferred agreement, a protected site or a partial row keeps its original
bed. Where the accepted survey covers all three new caps, a straight stair
row is a construction stage before the first schematic block. Three COBBLESTONE now pay for that row in one stage instead of three
later one-column repairs. Money, premium currency and rewards are unchanged.
Check the entire row before requesting payment and again after the worker
arrives. The worker debit and reservation share one durable city save before
the first native edit. A paid stage may resume over its own complete or partial
after-image. Complete that stage only after a cold region read confirms the
three blocks in their one or two chunks. A transient failure retries the same
paid row after five seconds. On runtimes without that persistence adapter,
new orders leave stair installation to grouped maintenance. An unmarked older
order keeps its original batch indices and material bill.
ArcCivs 0.1.421 reads older captures. Once a plan contains `stairPaths`,
resume it with a compatible build. Version 0.1.420 cannot validate those
positions as temporary path blocks. Downgrading the JAR alone is unsafe.
For N new flat caps this replaces up to N one-stone finishing repairs with
zero, leaving that much cobblestone available for other settlement orders.
The change creates no items and pays players 0 Vault coins and 0 tokens both
before and after. Ordinary repair, reinforcement, contracts and shop sales
keep their existing terms. An existing order still uses its saved surface.
The hall preserves its authored yard axis inside the plot. A signed avenue
owns the flight from the high tread onwards, including on a descent. Its
first two flat rows meet the hall without moving the street when it opens.

After a builder pays for the first part of a restored grade, the existing
proof orders the rest of that work. Finish the transition stairs across the
street and the remaining approved surface columns in the original order.
An inaccessible column can yield its turn, including after a restart. Ordering
does not reserve a worker or supersede the shared eight-probe budget.

During the first build of a reserved street, a straight eight-step start from
the hall can add an andesite walk on each side of the three-wide road. This
follows level sections of the first 32 steps of the axis and its cross street.
Farther out, through step 64, use the remaining budget to trim high natural
soil along the straight cross street. Leave the first grass row one block
above the road. New houses can lift a shared landing by at most two blocks
over the lowest sample, bounded by the median of nine dry terrain samples
and the lower of the two verges. Existing paid grades remain fixed.

For the first builder's hut on a fresh grid with paired gardens, use the
same nine samples and both verges. Raise the hut's cap by two only if the
median and both verges exceed the lowest sample by at least three. When
both three-wide garden landings are four or more below the proposed court,
lower their common grade by at most three. Keep it within three of the
exit and check that each producer street can climb out past its junctions.
Use the detached survey. If the relief changes and the mandatory first
order cannot be placed, try the old profile once in the same planning job.
An adopted plan or paid approach keeps its grade.

The one-block outlet beside a new builder's doorway may rest over intact
ice if two perpendicular columns of the current order fill the yard and
lane beside it. Require a clear two-block space, a signed earth support
and top on both sides, and the same supports in the world before placing
the turf. Leave the ice and water intact. This is a local check for the
first hut level. It does not change the general terrain support policy.

Secondary turns never widen. Beside the common stairs, grade the cheeks with
grass instead of laying a stone strip. Return to natural soil one step per row.
The usual cut or fill is at most five blocks. Only the first four rows beside
the hall allow up to seven. The optional pass captures at most 640
additional cells, plus bounded neighbour checks. Every changed block uses the
ordinary construction journal and is rechecked before a write. Retained
footways come only from the accepted survey and remain protected when a new
branch crosses them. A single snow layer is removable surface cover on the
graded verge. Thicker snow and unverified support still veto that column.
This adds no periodic road painting or terrain survey.

At the first grid junction the three lanes of the future cross street
interrupt the walk on both sides, even if the first order turns away.
A signed crossing fill can outlast a change in snow or grass cover when the
support and surrounding blocks remain safe. An old andesite strip can be
opened as one paid job only when one retained plan attests to all three
sidewalk cells and the other road passes straight through at that height.
Recheck all lanes, including finished cells. Bill only the changed blocks.
A missing or changed witness prevents the repair. Give a verified crossing
one turn in the bounded grade pass after broken rows and staircases, before
new construction can suspend ordinary paving. A neighbouring payment cannot
restart that crossing scan. A confirmed shortage releases the builder and
also prevents a background request for a substitute.

The initial grade removes opposing flights up to ten rows apart within
the original survey limits. A flattened inner landing can reveal a second
shorter rise, so recheck just that window. Paid heights and entrance
elevations remain fixed. This does not expand the limit for an existing road.

On a new street the grader may join two sustained levels over a short dry
gap of up to five rows. It keeps both outer landings and excludes turns,
crossings, reserved plots and previously paid lanes. A joined row cannot
justify another lift. New cut banks taper into exposed soil after reserving
the mandatory footprint and capture budget. In the 17-row Auto1 terrain
fixture the two sloping edges take 24 batches instead of 14 and the survey
covers 7,040 cells instead of 6,896. This is a one-time construction cost.

For retained earthworks the original signed walk remains reproducible.
Each contour above its first terrace needs at least six consecutive rows.
An already paid, unshared crest can be lowered only with the previous
walk, exact stair orientation, full bedding and the original grading record.
Already sealed work replays against its own before-images. At a long
one-step landing the builder can also taper a three-block strip outside
the road. This optional work preserves grass or podzol, leaves a soil
layer on stone, and yields to active construction. It grants no drops.

In the Auto1 replay the previous 1,031 ordinary receipts still cost 1,031
cobblestone. The forester and farm use another 15 and 9 respectively for
the actual lowered columns. Each eligible verge column costs one more,
up to 59 in the forester fixture, with no extra charge for clearing a
single short grass plant. No change to coin or premium token balances.

A missing retained floor in a physical city may also restore an AIR-only vertical
foundation down to its current solid base, within the existing 24-block terraform
limit including the floor. Every added foundation cell costs one additional
COBBLESTONE. The existing change vector carries the full bottom-up proof and
receipt; native validation checks every cell, permissions, source route and base.
Other blocks or liquids inside the gap refuse the repair. Foundation work may use
a reachable standing point up to three blocks below the floor under the ordinary
body, support and approach checks. It never grants remote arrival. Healthy columns
consume nothing again; old receipts retain their existing shape and payment.
A physical town with an empty active builder hut can request a safe adult for a
specific native maintenance target through ordinary critical staffing. The existing
bounded road observation first proves a candidate under a read-only prospective
assignment; that candidate grants no items, arrival or work. Only the ordinary
durable assignment enables a fresh work capture and its existing payment journal.
The single pending or selected column holds its worker through this handoff and
defers new development; stale, unfundable or exhausted work releases the claim with
bounded retry. Healthy roads leave staffing unchanged. Cargo and active resident
episodes remain protected, and upkeep does not borrow the last raw producers or
warehouse courier. Ordinary staffing can return the worker to the tavern afterward.
An observed route refusal records the standing point only within the current
selected upkeep work. A normal budgeted native refresh tries the remaining local
standing candidates for that same column; it grants no arrival or work credit.
Budget denial never returns the rejected standing. Completion, invalidation,
changed native work or exhaustion clears the exclusions with the selection;
exhaustion releases the claim through the existing bounded retry.
A physical builder retaining an upkeep target still travels for missing inputs.
Without a construction order it uses the existing selected upkeep requirements
and ordinary native pickup from its assigned hut, bounded by the existing
sixteen-item supply buffer, actual indexed stock and bag room. Existing courier
demand provides that input; the repair and its growth admission gate are unchanged.

Mine V5 adds paid timber frames, lower-level perimeter walls, rails around the central
opening and connected galleries to the existing single ladder shaft. V2/V3/V4 plans
and accepted receipt indices remain immutable. Native work uses the committed prefix
for standing admission rather than the finished mine mask, so future railings do not
reject a currently safe construction stance. Timber is collected with other supplies
when available; its absence stops only a step that actually consumes it.

Mine V7 retains the exact V6 step prefix and appends a finite lower floor. Frozen
V6 and V5 witnesses preserve prior paid openings during upgrade and restart;
unfinished predecessor branches never become completed by migration. Stable
cover/liquid denials remain cached until relevant terrain or protection changes,
including a draining `FluidLevelChangeEvent`, rather than repeated blind scans.
Inside its mine plan the worker may clear an interfering LAVA cell through a
single-cell securing receipt. That receipt grants no items, equipment changes or
excavation ordinal; owner/Lands, loaded chunks, reach and native receipt checks
remain required. WATER remains an ordinary hazard boundary.

Natural dripstone blocks provide rock and terrain cover. Dry pointed dripstone can be
cleared or replaced by the required mine shell, but never supplies cover. Waterlogged
pointed dripstone stops the action. Physical mining preserves native tool drops once;
autonomous terrain work retains its existing empty item outputs.
An upgraded V7 mouth may reuse the original placement capture only when it matches
a validated historical active mine. Its projection targets the current mouth, checks
the exact native before-state, and expires when the building identities, owner or world change.
The level-one medieval oak well keeps its eight perimeter tiles at the surface.
The central opening and the full shaft below are inspected. The original
envelope still covers recovery of an older receipt. A single snow layer is
removable by an exact mouth receipt. Formation of that layer below the
building bounds is suppressed only inside the active physical mouth.

At a dry physical level-one V7 entrance, the two ladder pairs around the
transfer floor can reach an existing air pocket before a side wall can be
sealed. Only a pending vestibule wall can wait during an action in open air.
Cutting the next stone still requires a secure frontier. A shallow wall
repair checks the paid floor, previous head cut, matching lower rung and
current native materials. This changes which ordered action can run.
It preserves the mine cursor format, supplies, ordinary tool use and drops.
Before and after, a reserve cycle produces one item in six seconds. Physical
excavation can replace that cycle, with no second payout. Vault, emeralds,
tokens and player XP receive no direct credit in either case.

After a V7 upgrade, an existing dry pocket just under the paid landing
can prevent the first two rungs from being installed. A miner standing
at the authored approach may line one exposed cell at a time, consuming
one carried cobblestone per wall. Every receipt rechecks the roof, backing,
exterior, dry pocket, reach and exact stance. The backing and ladder remain
separate paid actions. Damaged cover, fluids or another unsafe opening
retain the original refusal. This does not change order thresholds or
item, currency or XP rates. Lining awards no drops.

## Settlement commerce

Players may trade plain native resources near an active warehouse, with the town hall as fallback. The market buys only current settlement shortages and sells only stock beyond construction and production reserves. A physical emerald in its native containers pays for each quoted bundle; the city never issues emeralds or grants an opening purse. The ask supplies half the bid quantity. Vault, tokens and player XP are unchanged.

Auto commerce additionally protects one bid-sized batch of each material with proven operational demand, for the next work cycles. Both directions use this same reserve. This buffer belongs only to commerce: ordinary Auto supply grants and the shared logistics snapshot still target the original operational amount. An unknown paid construction bill never creates this extra demand from protected observed stock. Manual settlements retain their existing reserves.

The existing RAM inventory journal holds the exact quote and changes in up to36 player slots and at most16 local native holders before mutation. Native storage and player slots are locked and conserved together; in-process retries reuse accepted terms and cannot pay again. New transfers do not force player/container persistence or write per-operation receipts; after a crash, independently saved native state can differ from the last city checkpoint. Historical disk receipts retain their recovery terms. Public market access is separate from membership/container-edit authority. Distance, fresh supply evidence, actual stock and available slots are checked at admission.

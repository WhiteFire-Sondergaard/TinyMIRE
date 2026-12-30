# Acceptance scenarios

These scenarios record intended behavior for discussion and future tests.
They are not automated tests. Some underlying prototype behavior exists, but
the complete workflows below, including their stated policy, lock, zone, and
event semantics, are not implemented. Names and content are synthetic; do not
add private data from the existing MUCK.

A scenario can have several conditions and expected results. Each branch can
later become a separate automated test. Where a step fails, the operation
stops: subsequent success steps do not run. Exact messages and unresolved
policy choices should not be inferred from these examples.

## Executable description request

**Actors and objects:** Alice requests a description of a locally visible
thing owned by Bob. The site allows its description method to call Alice's
species method under the requester relationship.

**Expected:**

- The description's receiver is the thing, its requester and initiator are
  Alice, and its ordinary effective authority is Bob's. If Alice invoked a
  command script, that script is the immediate caller and the relationship
  is inherited rather than supplied as an arbitrary argument.
- The description may call Alice's species method when her individual
  policy permits, but it does not gain Alice's general property permissions
  or location. If Alice denies the method, the call is denied even when
  the site default permits it.
- If Bob is a wizard, wizard-bit privileges are unavailable to this
  description. A separately granted capability can still authorize its
  intended operation.
- `A{print:B}C{print:D}E` returns `BDACE`. An authorized property write
  completed before a later error remains committed, but buffered description
  output is discarded.
- Changing the thing's owner or revoking call permission invalidates an
  in-progress description without switching its principal. A withheld
  requester location produces the agreed non-object marker, not a room
  reference.

These are future acceptance goals; current `look` supports a restricted MPI
current-room description with buffered `{print}`, but not thing descriptions,
requester methods, property writes, or notifications. See
[executable descriptions](objectmethods.md#direction-for-executable-descriptions).

## Remote cinfo request

**Actors:** Alice is the requester; Bob is the persona being queried.

**Setup:** Alice and Bob are in different rooms. Alice requests Bob's cinfo.

**Expected:**

- Bob's cinfo method knows Alice is the requester.
- It may call Alice's species method if the request-scoped policy permits it,
  without receiving general access to Alice's properties.
- The request relationship does not reveal Alice's location.
- The method does not gain Alice's permissions.

**Open questions:** Which requester methods are available? Cinfo can
request a specific field or return a fixed set of fields when none is
specified; how is the requested field communicated in the request context?
How do field-specific permissions and denial responses work?

## Remote look request

**Actors:** Alice is the requester; Bob is the persona being queried.

**Setup:** Alice and Bob are in different rooms. Alice asks to look at Bob.

**Expected:** Alice cannot retrieve Bob's description through this remote
look. This is separate from the remote cinfo case above: permission to request
cinfo does not imply permission to retrieve a description.

**Open question:** Some unusual legacy cases allow remote description
viewing. Whether they are used enough to preserve, and under what policy,
remains undecided.

## Looking at an object in a persona's inventory

**Actors and objects:** Alice is the requester; Bob is the persona holding
the item; Item is the thing being examined.

**Setup:** Alice and Bob are in the same room. Alice asks to look at Item in
Bob's inventory.

**Expected:**

1. Check Bob's `_remote_look?` property. If it is not yes, stop; the
   description is not returned.
2. Check Item's `_remote_look?` property. If it is not yes, stop; the
   description is not returned.
3. If both checks pass, return Item's description.
4. Bob may optionally be informed that Alice looked at the item.

**Open question:** How and when should Bob be informed? On the existing MUCK,
the look program handles this; otherwise Bob receives no event indicating
the look. The notification's content and policy are not yet decided.

## Paging another persona

**Actors:** Alice is the sender; Bob is the targeted persona.

**Setup:** Alice and Bob are in different rooms. Alice pages Bob the
synthetic message `Hello Bob!`.

**Expected:**

- Check whether Alice has blocked or ignored Bob. If so, stop, do not deliver
  the message, and report an error.
- Also check whether Bob has blocked or ignored Alice. If so, stop and do
  not deliver the message. The response and information disclosed to Alice
  remain policy questions.
- If neither relevant check prevents the page, deliver the message to Bob.

**Legacy:** The existing page program checks Alice's block/ignore list, but
does not check the reverse. Blocking applies only to that program rather than
all relevant messaging. Both limitations are undesirable.

**Open questions:** How do personas block and unblock each other? How should
blocks apply across messaging types and what should an unsuccessful sender
be told without revealing private information?

## Using an exit to enter another zone

**Actors and objects:** Alice is the persona using North, an exit owned by
Bob. Forest is Alice's current room and contains North. North links to Glade,
a room within Another Zone.

**Setup:** Alice is in Forest and types North's name as a command. This
scenario covers the branch where the exit leads to another room, not every
possible exit destination.

**Expected sequence:**

1. Determine that North leads to another room. Check whether Alice is allowed
   to leave Forest. If not, notify Alice that she cannot leave and stop.
2. Evaluate North's lock. If it fails, display the fail message to Alice and
   the ofail message in Forest, then stop.
3. Check whether Alice is permitted in Another Zone. If not, notify Alice
   that access is prohibited and stop.
4. Display North's success message to Alice and its osuccess message to the
   other personas in Forest.
5. Alice stops receiving Forest's public messages and moves to Glade.
6. Display North's drop message to Alice and its odrop message to the other
   personas in Glade. Alice begins receiving Glade's public messages.

On any denial, Alice remains in Forest and none of the later success,
movement, or destination-message steps occur.

**Legacy:** Preventing a character from leaving a room is currently
convoluted and error-prone, and is reserved for special wizard-configured
purposes. See [lock expressions](locks.md) for legacy lock behavior. Current
zone blocking is performed by a program *after* movement: a zone-parent
property identifies blocked personas by dbref and creation date, and the program
sends a blocked persona home if they are not already there. The expected
sequence above instead checks zone access before movement.

**Open questions:** How are blocked personas identified in a zone going
forward? How should exit locks and room/zone policies interact? What are the
ordering and failure guarantees for messages, events, and movement?

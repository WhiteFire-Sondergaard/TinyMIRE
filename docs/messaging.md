# Messaging and presence

**Status:** Live room speech and an internal direct-notification boundary are
implemented for local testing. Other conversation types, presence controls,
history, and scripting hooks below remain design discussions.

`say` and `pose` deliver single-line messages to connected personas in the
speaker's room. All of the sender's connections receive the sender-facing
version. Delivery is best-effort and not persisted; the permissive prototype
policy does not provide privacy or blocking. See the
[command reference](builtin-commands.md) for current behavior.

`home` sends a departure announcement to other personas in the original
room, four private home messages to every connection using the moving
persona, and an arrival announcement to other personas in the home room.
Both room audiences are captured in the movement transaction using the
usual room-message permissions; delivery happens only after commit and
remains best-effort.

## Background and goals

The existing MUCK handles much of messaging and presence through MUF
programs. TinyMIRE aims to make them core services, with consistent
authorization and explicit privacy boundaries. They form part of the virtual
environment alongside users, processes, I/O, and persistent world data.
Messaging and presence must be considered while designing security, not
added later as privileged script side effects.

## Conversation types

| Type | Intended behavior |
|---|---|
| Room chat | Public conversation among personas currently in a room; participants change as they arrive and leave. |
| Whisper | A private interaction with one or several selected people in the room. It is part of the local roleplay and normally appears in the same output stream, but is not visible to the rest of the room. |
| Live conversation | Cross-world communication intended to feel like a live phone or chat conversation, potentially with multiple participants. |
| Persistent DM | An ongoing private conversation that need not represent a live interaction and can support delayed replies. |

These are intended directions, not finalized storage or user interfaces.
Live and persistent communication should be distinguishable rather than
overloading the existing `page` command for all purposes.

The current page program began as a way to summon someone and evolved into
cross-world IM/DM, private roleplay, and in-character phone or chat-app
communication. Pages are currently not persistent and cannot be sent to
offline users. The separate page `#mail` feature provides offline messages.
Group paging requires entering recipient names repeatedly, except for the
last recipient set, which is awkward and can lead to sending messages to the
wrong people.

Legacy page `#mail` uses MUF string encryption for social privacy concerns
inherited from another MUCK. The intended replacement is the new messaging
system, not a script encryption API. Existing mail may need to be decrypted
during import. Message privacy requires trusted administrators as well as
considered access controls and handling of imported data.

**Proposal:** Give multi-person conversations explicit identities and a
visible active context, so participants do not have to re-enter every name.
Make the destination clear when sending and receiving, even if output shares
a terminal stream with room activity. Switching context and recipient
confirmation need careful design to reduce accidental disclosure.

## Visibility, events, and authorization

**Direction:** Room `_listen` events currently see public room communication,
not private whispers. A room may react to public conversation to provide
environmental effects. The new system should preserve this boundary:
receiving a public event does not grant access to whispers or private
conversations, their content, or automatically their metadata.

Historically some exits attempted to intercept commands; legacy MUCKER bits
affected which commands could be overridden. Interception and event visibility
should instead be explicit security decisions. An override permission must
not automatically authorize observing a private message. See
[security](security.md) for actor, execution-context, and authorization
boundaries.

Presence, location, idle time, messaging permission, and account/persona
relationships are separate pieces of information. Permission to send a
message should not by itself disclose a recipient's location or alternate
personas. Some attributes may be available through locality, a zone-specific
rule, or a request-scoped relationship, but those are distinct relationships.
The exact rules are not yet settled.

The system should distinguish who can create a conversation, send to it,
receive messages, observe events, and access any history. What a room, a
script, a group, or an administrator can see requires explicit policy.

## Presence controls and blocking

The existing `wa` and `wft` programs are two presence implementations. Both
support granting and denying permission for others to know about a persona's
connection or disconnection. A core presence system needs to account for
those use cases and the privacy of alternate personas; it is not yet decided
how their existing rules or data map into the new system.

Blocking may apply to messages sent to personas and their objects, while
related bans can restrict entry to rooms or zones. Today separate MUF
implementations maintain separate lists for many functions. The intended
direction is a coherent policy rather than repeating that fragmentation.
How blocks interact with presence disclosure, conversation membership,
notifications, and existing messages remains open. See
[security](security.md).

## Open design questions

- What distinguishes a live conversation from a persistent DM in the UI,
  delivery guarantees, and in-character versus out-of-character use?
- What happens when a recipient is offline, unavailable, disconnected, or
  changes persona? Are offline delivery or queued messages optional?
- How are participants added or removed, and what history can a new or
  former participant access? How are participant lists disclosed?
- What retention, deletion, moderation, backup, and audit policies apply to
  persistent messages and their metadata?
- How should active conversations be selected, named, displayed, and switched
  to prevent messages going to the wrong recipients?
- How should room events react to speech without observing private messages
  or leaking participant activity?
- What presence and idle-time information is available to whom, and under
  which locality, zone, or request-scoped conditions?
- How should rate limits, delivery failures, ordering, and reconnect behavior
  work?

These decisions should be made with representative workflows from the
existing MUCK, including shared roleplay and accessibility needs, rather than
assuming every legacy page behavior maps to one new feature.

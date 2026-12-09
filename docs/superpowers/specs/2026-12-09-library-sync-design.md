# Library sync over Connect

**Want:** playlists, folders and liked songs match on the iPhone and Mac, with no cable or account. Both apps open and paired.

**Not:** history, downloads, settings. Android and web ignore the new message.

**Approaches:** over Connect (chosen: automatic, encrypted, already paired); a cable script on the Mac (quicker, manual); iCloud (needs a paid Apple account).

**Messages:** `library`, addressed to one device. `have` is an index (a hash per playlist and per 24 buckets of likes); `part` is up to 80 songs of one playlist, or of likes. A device sends its index when it changes and every 60 s; the other answers with its own and with parts for whatever differs.

**Merge:** songs and likes are the union, except for removals: each device notes what it removed (and what it later put back) with a time, sends those first, and the later one wins. Removals made before this was kept are unknown, so those items come back once. Name and folder: the later change (`placedAt`) wins. Playlists match by id, else by name; matched by name, both take the smaller id.

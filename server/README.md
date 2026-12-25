# Shadow server

A voice server of your own for the TeamSpeak module **Shadow**, as a Spring Boot program. People connect with TeamSpeak's
own dialog (*Connections > Connect*) and the address `shadow://voice.example.com`. They need the plugin and the module
Shadow; the server is not a TeamSpeak server and does not speak its protocol.

Calls between people need no server at all. They leave nothing behind. A Shadow server stays: channels, groups, rights,
members and bans are kept.

## Start it

Java 21 or newer.

```
mvn package
java -jar server/target/server/shadow-server.jar
```

How to get what it needs for building is in the [README](../README.md#build). Take the whole folder `server/target/server` to your computer or server. One single file: `mvn package -Psingle-jar`.

With Docker, in the folder [docker](../docker). As long as there is no release, run `mvn package` before:

```
cp .env.example .env          # and change it: name, slots, password, limits ...
docker compose up -d
docker compose logs shadow    # shows the privilege key
```

At the first start it prints a **privilege key**. Enter it in the connect dialog under *More > One-Time Privilege Key*, and
you are the admin.

Open port **9797 for TCP and UDP**. Without UDP it works too, but the sound stutters more easily.

## Without an open port: the tunnel

An admin right-clicks the server in the client and chooses **Start Tunnel**. **Tunnel > Copy Link** then gives a link such as
`shadow://abc...xyz.iroh`, which others open like any other address. This also works for a server on your own computer.

- The link stays the same, also after a restart, and an open tunnel opens again by itself. **New Link** makes the old one useless,
  **Stop Tunnel** closes it. Both disconnect everybody who came through it.
- **Whoever has the link can connect.** Set a password if it may get around: `shadow://abc...xyz.iroh?password=...` works too.
- It needs the permission `server.tunnel`, which only the group Server Admin has at first. `SHADOW_TUNNEL=false` forbids it for everybody.
- It uses [iroh](https://www.iroh.computer): its public servers help both sides to find each other, and pass on what cannot go
  directly. They cannot read it, because it is encrypted from the client to your server, but they see the IP addresses of both sides.
- For the server everybody in the tunnel comes from the address `tunnel`, so the limits for each address do not work there.
- The key of the link is in `tunnel.properties` in the folder for the data. Not possible with `SHADOW_TLS=off`.

## Settings

As environment variables, as arguments (`--shadow.slots=20`), or in an `application.yml` beside the jar.

| Variable | Usual | |
|---|---|---|
| `SERVER_PORT` | 9797 | then people write `shadow://voice.example.com:port` |
| `SHADOW_DATA` | `data` | the folder that holds everything. **Back it up**, with the certificate |
| `SHADOW_NAME` | Shadow server | for the first start, later in the client |
| `SHADOW_TEMPLATE` | none | for the first start: groups, channels, people and bans from a file, see below |
| `SHADOW_PASSWORD` | none | needed to connect |
| `SHADOW_SLOTS` | 64 | people at the same time, 0 for no limit |
| `SHADOW_CONNECTIONS` | 10 | at the same time from one address on the internet, 0 for no limit. Your own network has none |
| `SHADOW_UDP` | true | |
| `SHADOW_TUNNEL` | true | whether admins may open a tunnel, see above |
| `SHADOW_CODEC` | opus | how voices are sent: `opus` with 64 kbit/s, or `adpcm` with 200 kbit/s. Later in the client or the web panel, it changes at once for everybody |
| `SHADOW_TLS` | self | `self`: makes a certificate, clients remember it. `own`: yours, from `server.ssl.*`. `off`: a proxy in front does it |
| `SHADOW_ADDRESSES` | none | only if a proxy changes the `Host` header: the addresses people type |
| `SHADOW_FILES_LARGEST` | 25 | MB for one file in the chat, 0 for no files. Larger ones go directly from person to person |
| `SHADOW_FILES_HOURS` | 24 | until files are deleted. They also go when the server is restarted |
| `SHADOW_FILES_SPACE` | 1024 | MB for all files together |
| `SHADOW_VIDEO` | 10000 | the most kbit/s one person may send for a video, 0 for none. Each viewer needs as much from the server |
| `SHADOW_SOUNDS_MOST` | 50 | sounds on the soundboard, 0 for none |
| `SHADOW_SOUNDS_SECONDS` | 30 | for one sound, up to 40 |
| `SHADOW_LOG` | 90 | days until entries of the log are deleted, 0 for never. Reports and warnings stay |

Behind a proxy (Caddy, nginx) with port 443 people write `shadow://voice.example.com:443`. It has to pass on web sockets
at `/shadow` and `/shadow/line`, and the `Host` header. UDP then does not reach the server unless you forward it too; set `SHADOW_UDP=false`.
Also set `SERVER_FORWARD_HEADERS_STRATEGY=native` and let the proxy send `X-Forwarded-For`. Otherwise everybody seems to come
from the proxy, and one person who guesses passwords keeps all others out.

## A template for the first start

Without a template a new server has one channel and the groups Everybody, Moderator, Server Admin, and for channels Channel
Admin and Voice. All of that can be changed in TeamSpeak and in the web panel. To start with a server that is ready, put a
file such as [template.json](../docker/setup/template.json) in the folder `docker/setup` and set `SHADOW_TEMPLATE=/setup/template.json`
(without Docker the path of the file). It counts once. With a mistake in it the server does not start and says what is
wrong. Comments are fine.

| Field | |
|---|---|
| `name`, `welcome`, `slots`, `banner`, `bannerLink` | of the server. Pictures are files beside the template, PNG, JPEG or GIF up to 200 KB |
| `groups` | `name`, `rank` (1 to 1000, more is mightier), `prefix`, `icon`, `inherits` (the name of a lower group), `permissions`, `gives` (names of lower groups that its members may give to others; with the permission `group.give` it is all lower ones). One has `"everybody": true` and no rank. With `"channel": true` it is a group that people have in single channels. The highest one needs the permission `*` |
| `channels` | `name`, `topic`, `description`, `limit`, `password`, `moderated`, `text` (only for writing), `icon`, `rankJoin`, `rankLook`, `rankRead`, `rankTalk` (see [Permissions](#permissions)), `channels` (those below), `permissions` (by the name of a group, they count here and below). One has `"main": true`, where people arrive |
| `people` | who has groups before they come: `teamSpeak` (their unique ID), `name`, `about`, `groups`, `channels` (the name of a channel and the group there) |
| `bans` | `teamSpeak`, `name`, `reason` |

People from the list get their groups once somebody has **confirmed their identity** (their context menu > *Confirm TeamSpeak
Identity*), because at first a TeamSpeak ID is only what somebody says. Only somebody above all of these groups can do that.

## Channels

- Names such as `[cspacer1]Team`, `[*spacer2]=` or `[spacer3]---` make spacers, as in TeamSpeak.
- **Text channels** are only for writing. A double click opens their chat, nobody goes into them. Their messages stay until
  somebody with `channel.clear` clears them, also over a restart.
- `channel.look` and `channel.description` are allowed until something forbids them. With `-channel.look` for a group in a
  channel its members do not learn who is in it, only that these people are on the server.
- Links such as `shadow://voice.example.com?password=...` connect with a click in the chat. `shadow://callme` asks for a
  call with whoever wrote it.

**A channel with a password is encrypted with it.** The client makes a key of the password and keeps it; the server only
gets a word that proves that somebody knows it. Voices, the chat of the channel with its files, and videos can then be
heard, read and seen only by those who have entered the password. An admin who enters without it, or somebody who is moved
there, hears nothing until they enter it. What to know about it:

- A short password can be guessed by whoever runs the server. Use a long one.
- The server still sees who is in the channel, who speaks and when, and how much is sent.
- There are no whiteboards in such channels, because the server keeps them. Sounds of the soundboard are known to the server.
- Automations and bots can still write there; their messages are marked as not encrypted.
- Passwords in the template, from bots, or set in a web panel without HTTPS pass through the server once.
- Channels only for writing have no password; use permissions for them. The server can read their log.

## Permissions

A permission is a name such as `member.kick.server`. `-member.kick.server` forbids it, `member.*` is everything below, `*` is
everything. With the number of a channel in front (`12:voice.speak`) it counts there and below. The levels, the strongest
last: the groups by their rank, the group in a channel, what somebody has only for themself. The strongest level that says
anything decides; in it the nearest channel, then the exact name, then forbidden before allowed.

**The rank a channel needs.** A channel can ask for a rank to enter it, to see who is in it, to read its description, and to
talk in it (then it is moderated). Whoever has a group with this rank or a higher one passes, others do not. The first three
also count in the channels below, until one has a number of its own. A permission for just this channel goes before the
number: `12:channel.join` for a group lets it in anyway, `12:-channel.join` keeps it out. Nobody can ask for more than
their own rank.

Everybody manages only groups and people below their own rank, and gives only what they have. `group.give.` with the number of
a group is for this group only, whatever is in it. Groups and permissions can be for a time. `quiet.poke` and `quiet.chat` are for people who do not want to be poked or written to; those with
`member.disturb` still can, and so can everybody they have written to first. `*` does not include them.

## Web panel, automations, bots

The panel is at the address of the server in a browser (`https://voice.example.com:9797`). Logging in needs the permission
`web.login` and no password: be on the server with TeamSpeak, open the page on the same internet connection, and the
server sends you a code there. With the usual certificate of its own the browser warns; a certificate from a proxy or your own
one avoids that. Client and browser have to come the same way, both over IPv4 or both over IPv6. Behind Docker's own
proxy or one that does not pass addresses on, everybody seems to have the same address. The code is still needed then.

Automations (`rules.edit`) do something when something happens. They can hold scripts (`rules.script`); a script cannot
reach files or the network, but its memory has no limit, so give that right only to people you trust. Bots (`bot.edit`)
use an HTTP interface; the panel describes it.

## Database

Members, groups, rights, channels, bans and unused privilege keys are in a database, through Spring Data JPA. Usually that
is H2 in the file `shadow.mv.db` in the data folder, and there is nothing to set up. For PostgreSQL:

```
SPRING_DATASOURCE_URL=jdbc:postgresql://host/shadow
SPRING_DATASOURCE_USERNAME=shadow
SPRING_DATASOURCE_PASSWORD=...
```

or `docker compose -f compose.yml -f compose.postgres.yml up -d`. The tables are made at the first start. The server reads
them only when it starts, so change them by hand only while it is stopped, and give every server a database of its own.
Passwords of channels and privilege keys are stored as hashes.

## Identities

Everybody has a key that the module makes for them, and proves it when connecting. Rights belong to this key. TeamSpeak
does not let plugins sign with its identities, so the TeamSpeak ID is first only what somebody says; the first one to
say it keeps it. People with the right *Confirm identities* can check it: if both are on the same TeamSpeak server, its
answer shows that the ID is real. Until then it says "not confirmed".

## What the server sees

Everything between clients and server is encrypted (TLS 1.3, and AES-GCM for the sound over UDP), but not from the
server: whoever runs it could listen, and could see videos and whiteboards. Two things it cannot read: messages between two
people, also those that wait for somebody who is not here, with their files, and what happens in channels with a password
(see [Channels](#channels)). They are encrypted from person to person.

It keeps in its database the messages of text channels, whiteboards, sounds, pictures of people and groups, and the log
(who came, was kicked, banned, warned, got a group). It does not keep the messages of other channels, sound, videos or
IP addresses. Files in the chat are encrypted on the disk with keys that are only in memory.

Each person who speaks sends about 80 kbit/s with Opus, and the server sends that on to everybody else in the channel. Ten
people in a channel with one speaking need about 0.8 Mbit/s upload. With ADPCM it is 2.5 times as much.

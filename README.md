# Shadow

Private calls and voice servers of your own, **inside the TeamSpeak 3 client**. A Shadow server opens in a tab that looks and works
like any other server tab, with channels, groups, rights and a chat, but it is a program of its own and not a TeamSpeak server.

> A community project. It is not made, supported or endorsed by TeamSpeak Systems GmbH.

| Folder | What it is |
|---|---|
| [plugin](plugin) | The module for [ts3jbridge](https://github.com/ozanaaslan/ts3jbridge), for everybody who wants to call or connect |
| [server](server) | The server, with Spring Boot, a database and a web panel. All settings are in its [README](server/README.md) |
| [docker](docker) | Dockerfile, Compose files, an example for the settings and one for a server that is ready at the first start |

## What it can do

- **Calls without a server:** right-click somebody in TeamSpeak and call them. The sound goes from computer to computer, encrypted.
  Others can be added. Nothing stays behind.
- **Servers** with addresses such as `shadow://voice.example.com`, typed into TeamSpeak's own connect dialog or clicked in a chat.
  Several at once, next to normal servers.
- **A tunnel**, if you cannot open a port: right-click your server, **Start Tunnel**, and send the link to your friends. Good for a
  server on your own computer.
- **Channels** with spacers, icons, limits, passwords and channels only for writing. A channel with a password is encrypted with it, so
  that the server cannot listen.
- **Groups and rights** with a hierarchy, for single channels and for a time.
- **Web panel**, automations, scripts and bots.
- **Together with [other modules](https://github.com/ozanaaslan/ts3jbridge-modules):** Reworked Chat, Video, Whiteboard and Soundboard
  also work on Shadow servers.

## Begin

**To call or connect:** install [ts3jbridge](https://github.com/ozanaaslan/ts3jbridge), then drop `shadow.jar` and `direct.jar`
(Direct connections, from [ts3jbridge-modules](https://github.com/ozanaaslan/ts3jbridge-modules)) onto **Plugins → ts3jbridge → Module
Manager…** A direct call asks first, because both sides can then see the other's IP address.

**To run a server** with Docker, in the folder `docker`. Until the first release you have to build it before (see below):

```
cp .env.example .env          # and change it
docker compose up -d
docker compose logs shadow    # shows the privilege key that makes you the admin
```

Open port **9797 for TCP and UDP**, or use the tunnel. Without Docker: `java -jar server/target/server/shadow-server.jar`. More, also about backups,
proxies and what the server can see, is in the [README of the server](server/README.md).

## Build

You need JDK 25 and Maven 3.9. The SDK and the modules that Shadow uses are in no public Maven repository, so put
[ts3jbridge](https://github.com/ozanaaslan/ts3jbridge) and [ts3jbridge-modules](https://github.com/ozanaaslan/ts3jbridge-modules) next to
this folder.

**Windows:** `tools\dev.ps1 plugin` builds the module and copies it into the closed TeamSpeak, `tools\dev.ps1 server` builds the server,
`tools\dev.ps1 test` runs all tests. CLion shows the same as run configurations.

**Everywhere:**

```
mvn -f ../ts3jbridge/pom.xml install -pl ts3jbridge-sdk -am -DskipTests
mvn -f ../ts3jbridge-modules/pom.xml install -pl ts3jbridge-direct,ts3jbridge-files -am -DskipTests
mvn package
```

The module is then `plugin/target/shadow.jar`, the server the folder `server/target/server`.

**Inside:** in the module, `Calls` rings and connects, `Room` is a call or a server that one sees, `Remote` the connection to a server, `Tunnels` the way
through a tunnel,
`Voice`, `Jitter` and `Opus` the sound, `ChannelKey` encrypts channels with a password. Other modules get in through `ShadowSession`.
In the server, `Hub` decides everything, `State` is what is kept, `Lines` and `Udp` carry the sound, `Tunnel` lets people in without an open port, `Panel` and `Rules` are the web
panel and its automations.

## Licence

[GNU General Public License](LICENSE), version 3 or later, with a [permission to combine it with TeamSpeak](LICENSE-EXCEPTION.md).
Software from others is listed in [THIRD-PARTY.md](THIRD-PARTY.md). TeamSpeak is a trademark of its owner.

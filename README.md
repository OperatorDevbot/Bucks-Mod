# Bucks-Mod

A server-side Minecraft Fabric economy mod that adds a virtual currency system, player transactions, and an integrated economy database.

## Overview

Bucks Mod introduces an in-game economy where players can earn, manage, and transfer virtual currency.

The mod is designed to be self-contained: it manages its own database schema, player records, economy settings, and transaction history.

It supports both MariaDB and a JSON-based storage mode.

## Features

- **Player balances** — Each player has an individual Bucks balance.
- **Player-to-player payments** — Transfer currency between players.
- **Deposits and withdrawals** — Economy management through administrative operations.
- **Balance management** — Administrative balance adjustments and resets.
- **Payment requests** — Players can request payments from one another.
- **Daily payouts** — Scheduled payouts with configurable economy rules.
- **Transaction history** — Records economy activity, including payments and balance operations.
- **Persistent storage** — Player balances and economy data survive server restarts.

## Database Support

Bucks Mod supports MariaDB for persistent economy storage.

In database mode, the mod manages its own database schema and creates the required tables when the database is initialized.

The database includes:

| Table | Purpose |
|---|---|
| `bucks_schema_version` | Tracks database schema versions |
| `players` | Stores player UUIDs, usernames, and balances |
| `transactions` | Stores economy transaction history |
| `payment_requests` | Stores pending payment requests |
| `economy_settings` | Stores economy configuration and scheduling data |

### Automatic Database Initialization

The mod is responsible for creating and managing its database tables.

A server administrator should not need to manually create the tables.

The database migration system uses schema versioning to manage changes to the database structure.

### JSON Storage

JSON storage is also supported as an alternative to MariaDB.

When database mode is enabled, the mod uses MariaDB as its economy storage backend rather than writing economy data to the JSON files.

## Installation

1. Install the required Minecraft Fabric environment.
2. Download the Bucks Mod JAR.
3. Place the JAR inside the server's `mods` directory.
4. Configure the desired storage backend.
5. Start the Minecraft server.
6. Verify the mod initializes successfully.

For MariaDB installations, ensure the database server is reachable and the configured database account has the necessary permissions.

## Clean Installation

Bucks Mod is designed to initialize its database on a fresh installation.

During a clean-install test, the following were removed:

- Existing Bucks configuration files.
- Existing JSON economy data.
- The previous mod JAR.
- All existing tables in the Bucks database.

After installing the fresh JAR and starting the server, the mod successfully:

- Connected to MariaDB.
- Created its database tables.
- Registered new players.
- Stored correct player usernames.
- Initialized starting balances.
- Recorded transactions.
- Preserved data across a server restart.

This verified the self-contained database initialization process.

## Project Status

### Stage 2 — MariaDB Migration

**Status: Complete**

The MariaDB migration and clean-install initialization have been successfully tested.

Verified functionality includes:

- MariaDB connectivity.
- Automatic schema and table creation.
- Player registration.
- Username persistence.
- Starting balance initialization.
- Transaction recording.
- Persistence across server restarts.
- Fresh database initialization.

Additional economy operations and edge cases remain subject to testing.

## Development

Bucks Mod is developed using Java and Fabric.

Build the project using Gradle:

```bash
./gradlew build
```

On Windows:

```powershell
.\gradlew.bat build
```

The resulting mod JAR is generated in:

```text
build/libs/
```

## License

See the repository's license file for licensing and distribution terms.

---

**Bucks Mod** — A self-contained economy system for Minecraft Fabric servers.

# Settings

**What it does.** Reads the settings in `contracts/cli-and-config.md` from a Java properties file and from command
options, checks every value, and stops startup with a clear message for unknown names or bad values.

**How it is used.** `Settings.load(file, overrides)` in `dynamo.config`. Every command builds one with `--config` and
its options (`--gateway` overrides `gateway.address`). Values never change after startup.

**Design.** §6, and the defaults in §2.4, §3, §4, §7, and §10.

**Settings.** All of them; see the contract for each meaning, default, and tradeoff. A unit test reads the contract's table
and fails if the code and the contract disagree.

**Known limits.** Only `--gateway` maps to a setting. Other settings can be changed only in the file. N, W, and R are fixed
when the cluster is created: the gateway refuses to start with different values.

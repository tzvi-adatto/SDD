# Contract: Sample Client

Covers FR-015b and SC-013, and design §8 (DU-13). Package `dynamo.sample`.

A small command-line shopping cart that shows how an application uses the store. It uses only the
[client library](./client-library.md).

## Starting it

`bin/dynamo-cart <cart name> [--url http://localhost:8080]`

This opens a session on one cart and loads it. The key is `cart/` followed by the cart name in UTF-8, and the value
is a set in the `SetMerge` format. Exit codes: 0 for `quit` or end of input, and 2 for bad options.

## Commands

| Command | What it does |
|---------|--------------|
| `show` | Gets the cart, remembers its context, and prints it. If there is a conflict, prints every version |
| `add <item>` | Adds the item to the cart as last seen and puts it with the remembered context |
| `remove <item>` | Does the same without the item |
| `merge` | Calls `mergeAndSave` with `SetMerge`, then prints the merged cart |
| `quit` | Ends the session |

- `add` and `remove` do **not** get the cart first. Two sessions can therefore create a real conflict.
- After each successful change, the session remembers the new cart and context.
- While the session knows of a conflict, `add` and `remove` are refused with a message to `merge` first, because a
  plain put would discard the other versions.
- `merge` without a known conflict says that there is nothing to merge.
- Removed items can come back after a merge (design §4). The program says so when it merges, and the user can
  remove them again.

## What it tells the user

| Result | Message and next step |
|--------|-----------------------|
| Not found | The cart is empty. The next `add` uses an empty context |
| Invalid request | Shows the reason. Nothing was saved |
| Read failed | Asks the user to try `show` again. The remembered cart is unchanged |
| Unavailable | Nothing was saved, and the user can try again |
| Write outcome unknown | The change may or may not be saved. `add`, `remove`, and `merge` are refused until a `show` succeeds |
| Merge failed | Nothing was saved, and the conflict remains |

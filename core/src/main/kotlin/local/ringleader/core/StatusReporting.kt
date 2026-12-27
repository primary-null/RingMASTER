package local.ringleader.core

/**
 * Servers that are up but have stopped reporting. Proxmox VE lists such a node as "unknown" (a node that is down is
 * "offline") and all of its guests as "unknown", without figures. The usual cause is that its pvestatd service stopped.
 */
fun Overview.silentNodes(): List<String> = members.filter { member ->
    member.status == "unknown" && guests.filter { it.node == member.name }.all { it.status == "unknown" }
}.map { it.name }.sorted()

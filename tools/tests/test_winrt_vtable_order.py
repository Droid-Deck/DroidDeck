"""The WinRT vtables must be in the order the interface declares.

The shim hands out raw vtables: a caller indexes them by slot number, with no names
involved. So a single method in the wrong position does not raise an error anywhere --
the title reads the next property along and gets a value of the wrong type, or a
function pointer that means something else. That failure is silent, and it looks
exactly like the title "deciding not to" do something.

The expected orders below come from Windows' own metadata, read from
C:/Windows/System32/WinMetadata/Windows.Networking.winmd -- the same file the platform
uses to describe these types, not from documentation or from memory. Reading it is
what settled that two event slots sit at the front of XboxLiveDeviceAddress.

This test therefore does not check behaviour; it pins the contract that behaviour
depends on. Renumbering or reordering a vtable has to be a deliberate edit here too.
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

SHIM = Path(__file__).resolve().parents[1] / "xbox" / "uwp-host" / "uwp-services.c"

# The six IInspectable-style slots this host uses before any interface method.
PREFIX = ["QI", "AddRef", "Release", "get_iids", "get_class_name", "get_trust"]


def vtable_order(source: str, table_name: str) -> list[str]:
    """The function names a vtable lists, in slot order, without the prefix."""
    match = re.search(
        r"static const void \*" + re.escape(table_name) + r"\[\]\s*=\s*\{(.*?)\};",
        source,
        re.S,
    )
    if not match:
        raise AssertionError(f"{table_name} not found in the shim source")
    names = re.findall(r"\(\s*const void \*\s*\)\s*([A-Za-z_][A-Za-z0-9_]*)", match.group(1))
    # A vtable is laid out by interface, and the prefix slots come first.
    return names[len(PREFIX):]


class VtableOrderTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = SHIM.read_text(encoding="utf-8", errors="replace")

    def assert_order(self, table, expected):
        actual = vtable_order(self.source, table)
        self.assertEqual(len(actual), len(expected),
                         f"{table} has {len(actual)} slots, the interface declares {len(expected)}")
        for slot, (got, want) in enumerate(zip(actual, expected)):
            self.assertEqual(got, want, f"{table} slot {slot}")

    def test_device_address_matches_the_declared_order(self):
        # IXboxLiveDeviceAddress: the two SnapshotChanged event accessors come first,
        # so a vtable without them shifts every method by two.
        self.assert_order("xbl_devaddr_vtable", [
            "xbl_devaddr_add_SnapshotChanged",
            "xbl_devaddr_remove_SnapshotChanged",
            "xbl_devaddr_GetSnapshotAsBase64",
            "xbl_devaddr_GetSnapshotAsBuffer",
            "xbl_devaddr_GetSnapshotAsBytes",
            "xbl_devaddr_Compare",
            "xbl_devaddr_get_IsValid",
            "xbl_devaddr_get_IsLocal",
            "xbl_devaddr_get_NetworkAccessKind",
        ])

    def test_endpoint_pair_template_matches_the_declared_order(self):
        # Slot 2/3 and 4/5 are the two overloads of each Create call; their order is
        # part of the contract even though this host resolves them the same way.
        self.assert_order("xbl_ept_vtable", [
            "xbl_ept_add_Inbound",
            "xbl_ept_remove_Inbound",
            "xbl_ept_CreateEndpointPairAsync",
            "xbl_ept_CreateEndpointPairWithBehaviorsAsync",
            "xbl_ept_CreateEndpointPairForPortsAsync",
            "xbl_ept_CreateEndpointPairForPortsWithBehaviorsAsync",
            "xbl_ept_get_Name",
            "xbl_ept_get_SocketKind",
            "xbl_ept_get_InitiatorLower",
            "xbl_ept_get_InitiatorUpper",
            "xbl_ept_get_AcceptorLower",
            "xbl_ept_get_AcceptorUpper",
            "xbl_ept_get_EndpointPairs",
        ])

    def test_template_statics_matches_the_declared_order(self):
        self.assert_order("xbl_ept_statics_vtable", [
            "xbl_ept_GetTemplateByName",
            "xbl_ept_get_Templates",
        ])

    def test_device_address_statics_matches_the_declared_order(self):
        self.assert_order("xbl_devaddr_statics_vtable", [
            "xbl_devaddr_CreateFromSnapshotBase64",
            "xbl_devaddr_CreateFromSnapshotBuffer",
            "xbl_devaddr_CreateFromSnapshotBytes",
            "xbl_devaddr_GetLocal",
            "xbl_devaddr_get_MaxSnapshotBytesSize",
        ])


if __name__ == "__main__":
    unittest.main()

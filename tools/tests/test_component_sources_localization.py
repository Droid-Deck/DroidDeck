from collections import Counter
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET


RES = Path(__file__).resolve().parents[2] / "app/src/main/res"


def source_strings(path):
    return [
        (element.get("name"), "".join(element.itertext()))
        for element in ET.parse(path).getroot().findall("string")
        if element.get("name", "").startswith("sources_")
    ]


class ComponentSourcesLocalizationTest(unittest.TestCase):
    def test_each_locale_defines_all_source_strings_with_matching_placeholders(self):
        default = dict(source_strings(RES / "values/strings.xml"))
        self.assertTrue(default)
        for path in sorted(RES.glob("values-*/strings.xml")):
            with self.subTest(locale=path.parent.name):
                rows = source_strings(path)
                localized = dict(rows)
                self.assertEqual(len(rows), len(localized), "Duplicate source strings")
                self.assertEqual(localized.keys(), default.keys())
                for key, value in localized.items():
                    self.assertTrue(value.strip(), key)
                    self.assertEqual(
                        Counter(re.findall(r"%\d+\$s", value)),
                        Counter(re.findall(r"%\d+\$s", default[key])),
                        key,
                    )

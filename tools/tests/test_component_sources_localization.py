from collections import Counter
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET


RES = Path(__file__).resolve().parents[2] / "app/src/main/res"
FORMAT = re.compile(r"%(?:([0-9]+)\$)?([-#+ 0,(<]*)[0-9]*(?:\.[0-9]+)?([tT][a-zA-Z]|[a-zA-Z%])")


def format_arguments(value):
    arguments = Counter()
    implicit = 0
    previous = None
    for index, flags, conversion in FORMAT.findall(value):
        if conversion in ("%", "n"):
            continue
        # Java Formatter numbers ordinary conversions separately from explicit indices.
        if "<" not in flags:
            if index:
                previous = int(index)
            else:
                implicit += 1
                previous = implicit
        arguments[previous, conversion] += 1
    return arguments


def source_strings(path):
    return [
        (element.get("name"), "".join(element.itertext()))
        for element in ET.parse(path).getroot().findall("string")
        if element.get("name", "").startswith("sources_")
    ]


class ComponentSourcesLocalizationTest(unittest.TestCase):
    def test_formatter_counts_all_argument_types_and_skips_literals(self):
        self.assertEqual(Counter({(1, "s"): 1, (2, "d"): 1}), format_arguments("%1$s %2$d"))
        self.assertEqual(Counter({(1, "s"): 1}), format_arguments("%%2$d %n %s"))
        self.assertEqual(
            Counter({(1, "f"): 1, (2, "tY"): 1, (2, "tm"): 1}),
            format_arguments("%1$08.2f %2$tY-%<tm"),
        )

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
                    self.assertEqual(format_arguments(default[key]), format_arguments(value), key)

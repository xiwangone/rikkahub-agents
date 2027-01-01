#!/usr/bin/env python3
"""Use the Yao launcher label in the pinned keyboard's localized UI.

Run after both translation generators. Only change strings that name the
installed app. FlorisBoard credits and the external add-ons store keep their
own names.
"""
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


# Includes localized spellings and typos in the pinned translations.
UPSTREAM_NAME = re.compile(
    r"FlorisBoard|FlorisBorad|FlorsBoard|FlorîsBoard|FloriBoard|"
    r"TastieraFloris|ФлорисБоард|فلوریس بور?د",
    re.IGNORECASE,
)

# Compose expands {app_name} via ProvideLocalizedResources. Android XML,
# notifications and plain Resources.getString() need literal text instead.
COMPOSE_LABELS = {
    "settings__home__ime_not_enabled",
    "settings__home__ime_not_selected",
    "setup__grant_notification_permission__description",
    "about__title",
    "about__app_icon_content_description",
    "about__third_party_licenses__summary",
}
PLAIN_LABELS = {
    "pref__theme__source_assets",
    "crash_dialog__title",
    "crash_dialog__description",
    "crash_dialog__report_instructions",
    "crash_notification_channel__title",
    "crash_once_notification__title",
    "crash_multiple_notification__title",
}


def update(path, label):
    parser = ET.XMLParser(target=ET.TreeBuilder(insert_comments=True))
    tree = ET.parse(path, parser=parser)
    changed = False
    for element in tree.findall("string"):
        key = element.get("name")
        text = element.text or ""
        if key == "app_name":
            # Resolve the current variant, including Debug and Beta.
            value = "@string/floris_app_name"
        elif key in COMPOSE_LABELS:
            value = UPSTREAM_NAME.sub("{app_name}", text)
        elif key in PLAIN_LABELS:
            value = UPSTREAM_NAME.sub(label, text)
        else:
            continue
        if value != text:
            element.text = value
            changed = True
    if changed:
        tree.getroot().insert(0, ET.Comment(" Modified for Yao Keyboard. "))
        tree.write(path, encoding="utf-8")


if __name__ == "__main__":
    res = Path(sys.argv[1]) / "app/src/main/res"
    labels = ET.parse(res / "values/strings_dont_translate.xml")
    name = labels.findtext("item[@name='floris_app_name']")
    if not name:
        sys.exit("Missing keyboard label: floris_app_name")
    ET.register_namespace("tools", "http://schemas.android.com/tools")
    for strings in sorted(res.glob("values*/strings.xml")):
        update(strings, name)

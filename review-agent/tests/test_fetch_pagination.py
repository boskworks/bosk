"""Guard against silently truncated corpus fetches.

A missing --paginate on a list endpoint truncates it without error, which
previously made the review agents repeat settled comments. Every collection
fetch in fetch-prs.sh must request all pages.
"""
from __future__ import annotations

import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent.parent / "corpus" / "fetch-prs.sh"


class FetchPaginationTest(unittest.TestCase):
    def test_every_list_fetch_paginates(self):
        lines = SCRIPT.read_text().splitlines()
        gh_api_lines = [line for line in lines
                        if "gh api " in line and "--method" not in line
                        and "gh api \"repos/$REPO/pulls/$n\"" not in line]
        self.assertTrue(gh_api_lines)
        missing = [line.strip() for line in gh_api_lines if "--paginate" not in line]
        self.assertEqual(missing, [], "list fetches missing --paginate")


if __name__ == "__main__":
    unittest.main()

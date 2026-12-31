import unittest
from unittest import mock

from app.ocr_engine import run_tesseract_ocr, select_ocr_profile


class Phase7YOcrProfileTests(unittest.TestCase):
    def test_select_ocr_profile_eng_tel_uses_250_dpi_and_psm_4(self):
        self.assertEqual(select_ocr_profile("eng+tel"), (250, 4))
        self.assertEqual(select_ocr_profile("tel+eng"), (250, 4))
        self.assertEqual(select_ocr_profile(" ENG + TEL "), (250, 4))

    def test_select_ocr_profile_preserves_defaults_for_other_hints(self):
        for hint in (None, "", "eng", "tel", "hin", "eng+hin", "eng+tam", "eng+kan", "eng+mal", "eng+hin+tel+tam+kan+mal"):
            self.assertEqual(select_ocr_profile(hint), (180, None), f"Unexpected profile for {hint!r}")

    def test_run_tesseract_ocr_passes_psm_only_when_specified(self):
        with (
            mock.patch("app.ocr_engine.get_tesseract_cmd", return_value="tesseract"),
            mock.patch("app.ocr_engine._run_cancellable", return_value=(0, "level\ttext\tconf\tleft\ttop\twidth\theight\n", "")) as mock_run,
        ):
            run_tesseract_ocr("page.png", 100, 100, langs="eng+tel", psm=4)
            cmd_with_psm = mock_run.call_args[0][0]
            self.assertIn("--psm", cmd_with_psm)
            self.assertEqual(cmd_with_psm[cmd_with_psm.index("--psm") + 1], "4")

            run_tesseract_ocr("page.png", 100, 100, langs="eng", psm=None)
            cmd_without_psm = mock_run.call_args[0][0]
            self.assertNotIn("--psm", cmd_without_psm)


if __name__ == "__main__":
    unittest.main()


"""日志排版测试：模块名缩写、换行折叠、按显示宽度折行。"""

from __future__ import annotations

import logging
import unittest
from unittest.mock import patch

from app.logging_setup import CompactLogFormatter, shorten_logger_name


class LoggingLayoutTest(unittest.TestCase):
    def test_shorten_logger_name(self):
        self.assertEqual("zhilian", shorten_logger_name("app.workers.zhilian.zhilian"))
        self.assertEqual("liepin", shorten_logger_name("app.workers.liepin.liepin"))
        self.assertEqual("boss", shorten_logger_name("app.workers.boss.boss"))
        self.assertEqual("pending", shorten_logger_name("app.services.pending_job_service"))
        self.assertEqual("api.liepin", shorten_logger_name("app.routers.liepin"))
        self.assertEqual("custom.mod", shorten_logger_name("app.workers.custom.mod"))
        self.assertEqual("-", shorten_logger_name(""))

    def test_collapse_newlines_and_short_name(self):
        formatter = CompactLogFormatter(wrap=False)
        record = logging.LogRecord(
            name="app.workers.zhilian.zhilian",
            level=logging.INFO,
            pathname=__file__,
            lineno=1,
            msg="[智联] AI匹配跳过 | 岗位【%s】/公司【%s】",
            args=("后端\n开发工程师", "\n西安思航\n信息科技"),
            exc_info=None,
        )
        line = formatter.format(record)
        self.assertNotIn("\n", line)
        self.assertIn("zhilian", line)
        self.assertNotIn("app.workers.zhilian.zhilian", line)
        self.assertIn("后端 开发工程师", line)
        self.assertIn("西安思航 信息科技", line)
        # 折叠后中文标点两侧不残留多余空格
        msg = formatter.format(
            logging.LogRecord(
                name="app.workers.zhilian.zhilian",
                level=logging.INFO,
                pathname=__file__,
                lineno=1,
                msg="岗位【%s】/公司【%s】",
                args=("后端\n开发", "\n西安思航\n"),
                exc_info=None,
            )
        )
        self.assertIn("岗位【后端 开发】/公司【西安思航】", msg)

    def test_wrap_respects_display_width_and_indent(self):
        formatter = CompactLogFormatter(wrap=True)
        long_message = "[智联] " + "岗位匹配信息" * 20
        record = logging.LogRecord(
            name="app.workers.zhilian.zhilian",
            level=logging.INFO,
            pathname=__file__,
            lineno=1,
            msg=long_message,
            args=(),
            exc_info=None,
        )
        with patch("app.logging_setup.shutil.get_terminal_size", return_value=(100, 20)):
            output = formatter.format(record)
        lines = output.split("\n")
        self.assertGreater(len(lines), 1)
        # 续行以与消息正文起始列相同的空格缩进
        expected_indent = len(lines[0][: lines[0].find("[智联]")])
        for cont in lines[1:]:
            self.assertTrue(cont.startswith(" " * expected_indent))
            self.assertFalse(cont.startswith(" " * (expected_indent + 1)))


if __name__ == "__main__":
    unittest.main()

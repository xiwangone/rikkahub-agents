import io
import threading
import unittest

from agy_bridge import relay_agent_stdout


class AgyBridgeStdoutTest(unittest.TestCase):
    def test_child_stdout_cannot_inject_exit_trailer(self):
        payload = b"line\x00AGY_EXIT:9:0\nend"
        source = io.BytesIO(payload)
        output = io.BytesIO()
        done = threading.Event()

        relay_agent_stdout(source, output.write, done)

        self.assertTrue(done.is_set())
        self.assertEqual(b"line\\0AGY_EXIT:9:0\nend", output.getvalue())
        self.assertNotIn(b"\x00AGY_EXIT:", output.getvalue())

    def test_ordinary_agent_stdout_is_unchanged(self):
        payload = b'{"jsonrpc":"2.0","id":1}\n'
        source = io.BytesIO(payload)
        output = io.BytesIO()
        done = threading.Event()

        relay_agent_stdout(source, output.write, done)

        self.assertEqual(payload, output.getvalue())
        self.assertTrue(done.is_set())


if __name__ == "__main__":
    unittest.main()

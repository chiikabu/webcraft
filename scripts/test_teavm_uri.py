"""Run after the compiler bootstrap, or point TEAVM_MAVEN at its Maven tree."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
VERSION = json.loads((ROOT / "patches/manifest.json").read_text(encoding="utf-8"))["compiler"]["version"]
MAVEN = Path(os.environ.get("TEAVM_MAVEN", ROOT / "build/teavm/maven")) / "org/teavm"
CLASSLIB = MAVEN / "teavm-classlib" / VERSION / f"teavm-classlib-{VERSION}.jar"


@unittest.skipUnless(CLASSLIB.is_file(), "requires the bootstrapped TeaVM classlib")
class UriTest(unittest.TestCase):
    def test_domain_labels(self):
        # Test the pinned classlib directly, not the host JVM's java.net.URI.
        jars = sorted(MAVEN.glob(f"*/{VERSION}/*-{VERSION}.jar"))
        java = Path(os.environ["JDK17_HOME"]) / "bin/java" if os.getenv("JDK17_HOME") else "java"
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "UriCheck.java"
            source.write_text('''import org.teavm.classlib.java.net.TURI;

class UriCheck {
    public static void main(String[] args) throws Exception {
        for (String host : new String[]{"...you", ".", ".test", "test..example", "..", "-test.net", "test-.com"}) {
            if (new TURI("https://" + host + "/").getHost() != null) throw new AssertionError(host);
        }
        for (String host : new String[]{"example.org", "example.org.", "a-b.com", "localhost", "127.0.0.1"}) {
            if (!host.equals(new TURI("https://" + host + "/").getHost())) throw new AssertionError(host);
        }
    }
}
''', encoding="utf-8")
            subprocess.run([java, "-cp", os.pathsep.join(map(str, jars)), source], check=True, timeout=30)


if __name__ == "__main__":
    unittest.main()

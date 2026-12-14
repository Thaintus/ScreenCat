"""Locate host tools without embedding a developer's SDK or JDK installation path."""
import os
import shutil
from pathlib import Path


def java_tool(name):
    """Return the JDK 17+ executable for a JVM test (Windows or POSIX)."""
    if os.environ.get("JAVA_HOME"):
        return str(Path(os.environ["JAVA_HOME"]) / "bin" / (name + ".exe" if os.name == "nt" else name))
    executable = shutil.which(name)
    if executable:
        return executable
    raise RuntimeError("JDK 17 is required: set JAVA_HOME or add javac/java to PATH")


def android_jar():
    """The installed Android SDK used for Java compilation, not for device execution."""
    if os.environ.get("ANDROID_JAR"):
        return os.environ["ANDROID_JAR"]
    home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not home:
        raise RuntimeError("Set ANDROID_HOME or ANDROID_SDK_ROOT to your Android SDK")
    return str(Path(home) / "platforms" / "android-34" / "android.jar")

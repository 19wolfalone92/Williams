"""Extract exact source predicate for bounded JVM host checks, not Android."""
from pathlib import Path
import sys
base=Path(sys.argv[1])/'app/src/main/java/com/williamsbot';out=Path(sys.argv[2])
s=(base/'WilliamsSetupRules.kt').read_text();f=s[s.index('internal fun validWilliamsReversalBar('):s.index('internal data class WilliamsPendingFractal')];b=(base/'WilliamsClosedBarPolicy.kt').read_text();bar=b[b.index('internal data class WilliamsWaveBar('):];bar=bar[:bar.index('\n)')+2] if '\n)' in bar else bar.split('\n')[0];out.write_text('package com.williamsbot\n'+bar+'\n'+f)

"""Compile exact production declarations and actual JUnit tests; no Android runtime substitutes."""
import pathlib,re,sys,subprocess
root=pathlib.Path('.');out=pathlib.Path(sys.argv[1]);out.mkdir(parents=True,exist_ok=True)
src=root/'app/src/main/java/com/williamsbot';raw=(src/'NativeFuturesCampaignCoordinator.kt').read_text();other=(src/'StandaloneRuntime.kt').read_text()
def extract(text,n):
 pattern=r'^(?:private|internal) (?:const )?(?:fun|val) '+re.escape(n)+r'(?=[(:\s<])'
 matches=list(re.finditer(pattern,text,re.M));assert matches,n
 parts=[]
 for m in matches:
  # declarations have no top-level nested line; discard following docstrings/comments
  end=re.search(r'^\S',text[m.end():],re.M)
  # Need end of declaration including closing brace/parenthesis, not continuation lines.
  lines=text[m.start():].splitlines(); keep=[lines[0]]
  for line in lines[1:]:
   if line and not line[0].isspace():
    if line in ('}',')'):keep.append(line)
    break
   keep.append(line)
  parts.append('\n'.join(keep).rstrip())
 return '\n'.join(parts)
names=['ENTRY_ORDER_ACTIVE_STATUSES','ENTRY_ORDER_TERMINAL_STATUSES','TERMINAL_CAMPAIGN_STATUSES','FUTURES_MAX_ENTRY_RISK_PCT','FUTURES_MAX_PORTFOLIO_RISK_PCT','campaignLifecycleStatus','exchangeOrderStatus','isEntryCampaignReserved','futuresCampaignRiskRows','futuresQuoteRiskDecimal','futuresQuoteRiskUsdt','futuresQuoteRiskTransportBlocker']
if re.search(r'^internal fun futuresAddonRetainsRisk',raw,re.M):names.append('futuresAddonRetainsRisk')
(out/'ExactProduction.kt').write_text('package com.williamsbot\nimport org.json.*\nimport java.math.BigDecimal\nimport java.util.Locale\n'+ '\n\n'.join(extract(raw,n) for n in names)+'\n')
maven=pathlib.Path('/mnt/data/toolchain/maven'); jars=[maven/'org/json/json/20240303/json-20240303.jar',maven/'junit/junit/4.13.2/junit-4.13.2.jar',maven/'org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar'];cp=':'.join(map(str,jars));test=root/'app/src/test/java/com/williamsbot';jar=out/'tests.jar'
subprocess.run(['kotlinc',str(out/'ExactProduction.kt'),str(src/'FuturesStrictQuoteCap.kt'),str(test/'R108AddonReservationTest.kt'),str(test/'R51QuoteRiskTest.kt'),'-cp',cp,'-include-runtime','-d',str(jar)],check=True)
sys.exit(subprocess.call(['java','-cp',str(jar)+':'+cp,'org.junit.runner.JUnitCore','com.williamsbot.R108AddonReservationTest','com.williamsbot.R51QuoteRiskTest']))

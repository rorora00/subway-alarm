"""에뮬레이터에서 '화면 꺼진 상태 알람'을 자동 확인하는 스모크 테스트"""
import re, subprocess, sys, time, xml.etree.ElementTree as ET

P = 'kr.rorora.subwayalarm'
results = []

def sh(cmd, check=False):
    r = subprocess.run(cmd, shell=True, capture_output=True, text=True)
    if check and r.returncode: print(r.stdout, r.stderr); sys.exit(1)
    return r.stdout

def adb(c): return sh('adb ' + c)

def check(name, ok, detail=''):
    results.append((name, ok)); print(('PASS ' if ok else 'FAIL ') + name, detail, flush=True)

def nodes():
    adb('shell uiautomator dump /sdcard/ui.xml'); adb('pull /sdcard/ui.xml ui.xml')
    out = []
    for n in ET.parse('ui.xml').iter('node'):
        t = (n.get('text') or '') + (n.get('content-desc') or '')
        x1, y1, x2, y2 = map(int, re.findall(r'\d+', n.get('bounds')))
        out.append((t, (x1, y1, x2, y2)))
    return out

def find(label, tries=4):
    for k in range(tries):
        for t, b in nodes():
            if t.strip() == label and b[3] > b[1]: return b
        if k < tries - 1: adb('shell input swipe 540 1600 540 900 300'); time.sleep(1)
    return None

def tap(b): adb(f'shell input tap {(b[0]+b[2])//2} {(b[1]+b[3])//2}'); time.sleep(1.5)

def geo(lat, lng): adb(f'emu geo fix {lng} {lat}')

adb(f'install -r subway-alarm.apk')
for k in range(24):  # 에뮬레이터 인터넷 연결 대기 (최대 2분) — 지도 라이브러리 로드에 필요
    if '200' in adb('shell "curl -s -o /dev/null -w %{http_code} https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"') or ' 0% packet loss' in adb('shell ping -c1 -W3 unpkg.com'):
        print('인터넷 연결됨', k, flush=True); break
    time.sleep(5)
for perm in ['ACCESS_FINE_LOCATION', 'ACCESS_COARSE_LOCATION', 'POST_NOTIFICATIONS']:
    adb(f'shell pm grant {P} android.permission.{perm}')
adb('shell cmd location set-location-enabled true')
geo(37.60, 126.90)  # 목적지에서 먼 곳
# 지도(인터넷 필요)가 뜰 때까지 최대 4번 앱 재실행 — 에뮬레이터 네트워크가 늦게 붙는 경우 대비
mp = None
for attempt in range(4):
    adb(f'shell am force-stop {P}'); adb(f'shell am start -n {P}/.MainActivity'); time.sleep(20 + attempt * 10)
    mp = next((b for t, b in nodes() if t.startswith('Zoom in Zoom out')), None)
    if mp: break
    print('지도 미표시, 재시도', attempt + 1, flush=True)

# 지도 가운데를 탭해 목적지 지정
check('앱 화면·지도 표시', bool(mp), str(mp))
if not mp: adb('exec-out screencap -p > fail.png'); sys.exit(1)
adb(f'shell input tap {(mp[0] + mp[2]) // 2} {(mp[1] + mp[3]) // 2}'); time.sleep(2)
dest = next((t for t, _ in nodes() if t.startswith('지도 지점')), '')
m = re.search(r'\(([\d.]+), ([\d.]+)\)', dest)
check('지도 탭으로 목적지 지정', bool(m), dest)
if not m: sys.exit(1)
dlat, dlng = float(m.group(1)), float(m.group(2))

tap(find('알림 시작')); time.sleep(5)
svc = adb('shell dumpsys activity services ' + P)
check('백그라운드 서비스 실행', 'AlarmService' in svc)
check('추적 알림 표시', '하차 알람 추적 중' in adb('shell dumpsys notification --noredact'))

# 화면 끄고 홈으로 → 백그라운드에서 목적지 도착
adb('shell input keyevent KEYCODE_HOME'); adb('shell input keyevent KEYCODE_SLEEP'); time.sleep(10)
check('화면 꺼짐 확인', 'mWakefulness=Asleep' in adb('shell dumpsys power') or 'Dozing' in adb('shell dumpsys power'))
for k in range(5):  # 목적지 쪽으로 이동
    geo(dlat + 0.01 * (4 - k) / 4, dlng); time.sleep(4)
time.sleep(10)

noti = adb('shell dumpsys notification --noredact')
check('도착 알람 알림', '곧 도착합니다' in noti)
vib = adb('shell dumpsys vibrator_manager')
i = vib.find('mCurrentVibration')
blk = vib[i:i + 600] if i >= 0 else ''
print('--- vibrator ---\n' + blk, flush=True)
check('진동 반복 중 (끌 때까지 반복)', 'status: running' in blk and 'repeat=0' in blk)
print('FSI appop:', adb(f'shell appops get {P} USE_FULL_SCREEN_INTENT').strip(), flush=True)
check('화면 켜짐(전체화면 알람)', 'mWakefulness=Awake' in adb('shell dumpsys power'))
adb('exec-out screencap -p > alarm.png')

# 알림창을 펼쳐 알람 알림의 [진동 끄기] 누르기 (사용자가 가장 많이 쓰는 경로)
adb('shell wm dismiss-keyguard'); adb('shell cmd statusbar expand-notifications'); time.sleep(2)
off = find('진동 끄기', tries=1)
check('알림의 [진동 끄기] 버튼', bool(off))
if off: tap(off)
time.sleep(3)
noti = adb('shell dumpsys notification --noredact')
check('진동 끄기 후 알림 해제', '곧 도착합니다' not in noti)
check('진동 끄기 후 서비스 종료', 'AlarmService' not in adb('shell dumpsys activity services ' + P))
check('진동 끄기 후 진동 멈춤', 'status: running' not in adb('shell dumpsys vibrator_manager').split('mCurrentVibration')[-1][:300])
adb('exec-out screencap -p > after_off.png')

adb('logcat -d -s AndroidRuntime:E chromium:I > logcat.txt')
print('\n'.join(('✅ ' if ok else '❌ ') + n for n, ok in results))
sys.exit(0 if all(ok for _, ok in results) else 1)

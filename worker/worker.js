// 하차 알람 실시간 열차 위치 중계 (Cloudflare Worker)
// 서울 열린데이터광장 API는 http 전용이라 https 앱에서 직접 호출 불가 → 이 Worker가 대신 호출.
// API 키는 Worker 비밀값(SEOUL_KEY)으로만 보관되어 공개 페이지에 노출되지 않음.
const ALLOWED_ORIGIN = 'https://rorora00.github.io';
const LINES = new Set(['1호선', '2호선', '3호선', '4호선', '5호선', '6호선', '7호선', '8호선', '9호선',
  '경의중앙선', '공항철도', '경춘선', '수인분당선', '신분당선', '우이신설선', '서해선', '경강선', 'GTX-A', '신림선']);

function json(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      'content-type': 'application/json; charset=utf-8',
      'access-control-allow-origin': ALLOWED_ORIGIN,
      'cache-control': 'no-store',
    },
  });
}

// 노선별 10초 캐시: 여러 사용자가 같은 노선을 봐도 서울 API는 10초에 한 번만 호출 (키 사용량 보호)
const cache = new Map();

export default {
  async fetch(req, env) {
    const origin = req.headers.get('Origin');
    if (origin && origin !== ALLOWED_ORIGIN) return json({ error: '허용되지 않은 출처' }, 403);
    const line = new URL(req.url).searchParams.get('line') || '';
    if (!LINES.has(line)) return json({ error: '지원하지 않는 노선' }, 400);
    const hit = cache.get(line);
    if (hit && Date.now() - hit.t < 10000) return json(hit.body);
    if (!env.SEOUL_KEY) return json({ error: '서버에 API 키가 설정되지 않음' }, 500);
    try {
      const url = `http://swopenapi.seoul.go.kr/api/subway/${encodeURIComponent(env.SEOUL_KEY)}/json/realtimePosition/0/200/${encodeURIComponent(line)}`;
      const d = await (await fetch(url)).json();
      const list = d.realtimePositionList || [];
      const code = (d.errorMessage || d).code || '';
      if (!list.length && code !== 'INFO-200') return json({ error: (d.errorMessage || d).message || 'API 오류' }, 502);
      // 필요한 필드만 전달: 열차번호, 현재역, 종착역, 상태(0진입 1도착 2출발 3전역출발), 상하행(0상행/내선 1하행/외선), 수신시각
      const body = { trains: list.map(t => ({ no: t.trainNo, st: t.statnNm, to: t.statnTnm, s: t.trainSttus, ud: t.updnLine, at: t.recptnDt })) };
      cache.set(line, { t: Date.now(), body });
      return json(body);
    } catch {
      return json({ error: '실시간 서버 연결 실패' }, 502);
    }
  },
};

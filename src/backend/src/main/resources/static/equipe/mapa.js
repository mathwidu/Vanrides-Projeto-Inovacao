(() => {
  'use strict';

  const svgNamespace = 'http://www.w3.org/2000/svg';
  const metersPerUnit = 7.5;
  const radiusMeters = 800;
  const metersPerMinute = 500;
  const radiusUnits = radiusMeters / metersPerUnit;
  const phonePattern = /^\+[1-9][0-9]{7,14}$/;
  const noticeText = 'O veículo está se aproximando do seu ponto. Aguarde no local combinado; a passagem não confirma embarque.';
  const route = [[60, 480], [380, 480], [380, 300], [700, 300], [700, 110], [930, 110]];
  const stopData = [
    { name: 'Ana', x: 330, y: 480, label: [0, -38, 'middle'] },
    { name: 'Luciano', x: 500, y: 300, label: [0, -38, 'middle'] },
    { name: 'Bruno', x: 700, y: 170, label: [34, 8, 'start'] },
  ];
  const mainRoadsY = [110, 300, 480];
  const minorRoadsY = [205, 405, 560];
  const mainRoadsX = [380, 700];
  const minorRoadsX = [140, 250, 540, 830, 930];
  const trees = [[440, 360], [470, 430], [520, 380], [570, 440], [610, 365], [640, 425], [455, 395], [600, 400]];
  const failures = {
    INVALID_CREDENTIAL: 'sessão encerrada',
    INVALID_PAYLOAD: 'pedido inválido',
    ACTION_NOT_ALLOWED: 'número não liberado ou cadastro inativo',
    RESOURCE_NOT_ACCESSIBLE: 'número não encontrado',
    WHATSAPP_NOT_FOUND: 'número não confirmado no WhatsApp',
    CONVERSATION_PAUSED: 'conversa pausada',
    PARTICIPANT_NOT_CONTACTED: 'a pessoa ainda não falou com o bot',
    IDEMPOTENCY_CONFLICT: 'pedido repetido com outro telefone',
    ADMISSION_CONFLICT: 'número com cadastro em conflito',
    APPROACH_MESSAGES_OFF: 'avisos de chegada desligados (mande "ligar avisos chegada" ao bot)',
    RATE_LIMITED: 'aguarde 1 minuto para repetir',
    DEPENDENCY_UNAVAILABLE: 'serviço indisponível',
  };
  const stateClasses = { sending: 'is-near', sent: 'is-sent', failed: 'is-failed', local: 'is-local' };
  const toggleButton = document.getElementById('trip-toggle');
  const resetButton = document.getElementById('trip-reset');
  const durationSelect = document.getElementById('trip-duration');
  const stateText = document.getElementById('trip-state');
  const nextText = document.getElementById('trip-next');
  const distanceText = document.getElementById('trip-distance');
  const etaText = document.getElementById('trip-eta');
  const mapBox = document.getElementById('trip-map');
  const svg = document.getElementById('trip-svg');
  const toast = document.getElementById('trip-toast');
  const stopList = document.getElementById('trip-stops');

  if (!toggleButton || !resetButton || !durationSelect || !stateText || !nextText || !distanceText
    || !etaText || !mapBox || !svg || !toast || !stopList) return;

  const legs = [];
  let routeLength = 0;
  for (let i = 1; i < route.length; i++) {
    const [x1, y1] = route[i - 1];
    const [x2, y2] = route[i];
    const length = Math.hypot(x2 - x1, y2 - y1);
    legs.push({ x1, y1, x2, y2, length, start: routeLength });
    routeLength += length;
  }

  const stops = [];
  let van;
  let vanLabel;
  let routeDone;
  let distance = 0;
  let running = false;
  let started = false;
  let finished = false;
  let frame = 0;
  let lastTime = 0;
  let runId = 0;
  let toastTimer = 0;

  function pointAt(at) {
    const clamped = Math.min(Math.max(at, 0), routeLength);
    const leg = legs.find(item => clamped <= item.start + item.length) || legs[legs.length - 1];
    const t = (clamped - leg.start) / leg.length;
    return { x: leg.x1 + (leg.x2 - leg.x1) * t, y: leg.y1 + (leg.y2 - leg.y1) * t };
  }

  function headingAt(at) {
    const before = pointAt(at - 12);
    const after = pointAt(at + 12);
    return Math.atan2(after.y - before.y, after.x - before.x) * 180 / Math.PI;
  }

  function routeDistanceOf(x, y) {
    let best = { gap: Infinity, at: 0 };
    for (const leg of legs) {
      const dx = leg.x2 - leg.x1;
      const dy = leg.y2 - leg.y1;
      const t = Math.min(Math.max(((x - leg.x1) * dx + (y - leg.y1) * dy) / (leg.length * leg.length), 0), 1);
      const gap = Math.hypot(x - (leg.x1 + dx * t), y - (leg.y1 + dy * t));
      if (gap < best.gap) best = { gap, at: leg.start + t * leg.length };
    }
    return best.at;
  }

  function node(tag, attributes, parent) {
    const element = document.createElementNS(svgNamespace, tag);
    for (const [name, value] of Object.entries(attributes)) element.setAttribute(name, value);
    if (parent) parent.append(element);
    return element;
  }

  function line(x1, y1, x2, y2, className, parent) {
    return node('line', { x1, y1, x2, y2, class: className }, parent);
  }

  function pill(parent, text, x, y, anchor, className) {
    const width = text.length * 11 + 26;
    const left = anchor === 'middle' ? x - width / 2 : anchor === 'end' ? x - width : x;
    const group = node('g', { class: className }, parent);
    node('rect', { x: left, y: y - 17, width, height: 34, rx: 17, class: 'map-label-box' }, group);
    node('text', { x: left + width / 2, y, class: 'map-label-text' }, group).textContent = text;
    return group;
  }

  function drawRoads(parent) {
    const roads = [
      ...minorRoadsY.map(y => [0, y, 1000, y, 'map-road-minor']),
      ...minorRoadsX.map(x => [x, 0, x, 600, 'map-road-minor']),
      ...mainRoadsY.map(y => [0, y, 1000, y, 'map-road-main']),
      ...mainRoadsX.map(x => [x, 0, x, 600, 'map-road-main']),
    ];
    for (const [x1, y1, x2, y2, className] of roads) line(x1, y1, x2, y2, `${className} map-road-edge`, parent);
    for (const [x1, y1, x2, y2, className] of roads) line(x1, y1, x2, y2, className, parent);
  }

  function drawMap() {
    node('rect', { x: 0, y: 0, width: 1000, height: 600, class: 'map-ground' }, svg);
    node('path', { d: 'M1020 290 C 930 370 880 470 830 630', class: 'map-river' }, svg);
    drawRoads(node('g', {}, svg));
    node('rect', { x: 410, y: 335, width: 270, height: 125, rx: 22, class: 'map-park' }, svg);
    for (const [cx, cy] of trees) node('circle', { cx, cy, r: 11, class: 'map-tree' }, svg);

    const radii = node('g', {}, svg);
    const path = route.map(([x, y], index) => `${index ? 'L' : 'M'}${x} ${y}`).join(' ');
    node('path', { d: path, class: 'route-casing' }, svg);
    node('path', { d: path, class: 'route-base' }, svg);
    routeDone = node('path', { d: path, class: 'route-done', 'stroke-dasharray': `0 ${routeLength}` }, svg);

    const [startX, startY] = route[0];
    const start = node('g', {}, svg);
    node('circle', { cx: startX, cy: startY, r: 13, class: 'map-start' }, start);
    pill(start, 'Início', startX, startY - 38, 'middle', 'map-label');

    const [endX, endY] = route[route.length - 1];
    const university = node('g', { transform: `translate(${endX} ${endY})` }, svg);
    node('rect', { x: -19, y: -19, width: 38, height: 38, rx: 8, class: 'map-university' }, university);
    node('text', { x: 0, y: 1, class: 'map-university-letter' }, university).textContent = 'U';
    pill(university, 'Universidade', 40, -38, 'end', 'map-label');

    stopData.forEach((data, index) => {
      const circle = node('circle', { cx: data.x, cy: data.y, r: radiusUnits, class: 'radius' }, radii);
      const marker = node('g', { transform: `translate(${data.x} ${data.y})`, class: 'stop-marker' }, svg);
      node('circle', { r: 18, class: 'stop-pin' }, marker);
      node('text', { x: 0, y: 1, class: 'stop-number' }, marker).textContent = String(index + 1);
      pill(marker, data.name, data.label[0], data.label[1], data.label[2], 'map-label');
      stops.push({ ...data, distance: routeDistanceOf(data.x, data.y), circle, marker, state: 'waiting', operationId: '' });
    });

    const scale = node('g', { class: 'map-scale' }, svg);
    const scaleLength = 2000 / metersPerUnit;
    line(36, 574, 36 + scaleLength, 574, 'map-scale-line', scale);
    line(36, 566, 36, 582, 'map-scale-line', scale);
    line(36 + scaleLength, 566, 36 + scaleLength, 582, 'map-scale-line', scale);
    node('text', { x: 36 + scaleLength / 2, y: 556, class: 'map-scale-text' }, scale).textContent = '2 km';

    van = node('g', { class: 'van' }, svg);
    node('circle', { r: 30, class: 'van-halo' }, van);
    node('rect', { x: -21, y: -12, width: 42, height: 24, rx: 7, class: 'van-body' }, van);
    node('rect', { x: 8, y: -9, width: 9, height: 18, rx: 3, class: 'van-window' }, van);
    node('rect', { x: -15, y: -8, width: 18, height: 6, rx: 2, class: 'van-window' }, van);
    node('rect', { x: -15, y: 2, width: 18, height: 6, rx: 2, class: 'van-window' }, van);
    vanLabel = node('g', {}, svg);
    pill(vanLabel, 'Jorge', 0, 0, 'middle', 'map-label');
  }

  function drawStopRows() {
    stops.forEach((stop, index) => {
      const row = document.createElement('li');
      row.className = 'trip-stop';

      const number = document.createElement('span');
      number.className = 'trip-stop-number';
      number.textContent = String(index + 1);

      const name = document.createElement('strong');
      name.className = 'trip-stop-name';
      name.textContent = stop.name;

      const field = document.createElement('div');
      const label = document.createElement('label');
      label.htmlFor = `trip-phone-${index}`;
      label.textContent = `WhatsApp de ${stop.name} (opcional)`;
      const input = document.createElement('input');
      input.id = label.htmlFor;
      input.type = 'tel';
      input.inputMode = 'tel';
      input.autocomplete = 'off';
      input.placeholder = '+5551…';
      input.maxLength = 24;
      field.append(label, input);

      const badge = document.createElement('span');
      badge.className = 'trip-badge';

      row.append(number, name, field, badge);
      stopList.append(row);
      stop.input = input;
      stop.badge = badge;
    });
  }

  function clock() {
    return new Date().toLocaleTimeString('pt-BR', { hour12: false });
  }

  function setStatus(stop, state, text) {
    stop.state = state;
    stop.badge.dataset.state = state;
    stop.badge.textContent = text;
    for (const className of Object.values(stateClasses)) {
      stop.circle.classList.remove(className);
      stop.marker.classList.remove(className);
    }
    if (stateClasses[state]) {
      stop.circle.classList.add(stateClasses[state]);
      stop.marker.classList.add(stateClasses[state]);
    }
  }

  function hideToast() {
    clearTimeout(toastTimer);
    toast.hidden = true;
    toast.replaceChildren();
  }

  function showToast(stop) {
    clearTimeout(toastTimer);
    const title = document.createElement('strong');
    title.textContent = `VanRides · aviso para ${stop.name}`;
    const body = document.createElement('p');
    body.textContent = noticeText;
    toast.replaceChildren(title, body);
    toast.hidden = false;
    toastTimer = setTimeout(hideToast, 8000);
  }

  function formatDistance(units) {
    const meters = Math.max(units, 0) * metersPerUnit;
    if (meters >= 1000) return `${(meters / 1000).toLocaleString('pt-BR', { minimumFractionDigits: 1, maximumFractionDigits: 1 })} km`;
    return `${Math.round(meters / 10) * 10} m`;
  }

  function formatEta(units) {
    const minutes = Math.max(units, 0) * metersPerUnit / metersPerMinute;
    return `${minutes.toLocaleString('pt-BR', { minimumFractionDigits: 1, maximumFractionDigits: 1 })} min`;
  }

  function renderHud() {
    const next = stops.find(stop => stop.distance > distance);
    const target = next ? next.distance : routeLength;
    nextText.textContent = next ? next.name : 'Universidade';
    distanceText.textContent = formatDistance(target - distance);
    etaText.textContent = formatEta(target - distance);
  }

  function renderVan() {
    const { x, y } = pointAt(distance);
    van.setAttribute('transform', `translate(${x} ${y}) rotate(${headingAt(distance)})`);
    vanLabel.setAttribute('transform', `translate(${x} ${y + 46})`);
    routeDone.setAttribute('stroke-dasharray', `${distance} ${routeLength}`);
  }

  function renderState() {
    mapBox.classList.toggle('is-running', running);
    if (running) {
      toggleButton.textContent = 'Pausar';
      stateText.textContent = 'Viagem em andamento.';
    } else if (finished) {
      toggleButton.textContent = 'Iniciar';
      stateText.textContent = 'A van chegou à Universidade.';
    } else if (started) {
      toggleButton.textContent = 'Continuar';
      stateText.textContent = 'Viagem pausada.';
    } else {
      toggleButton.textContent = 'Iniciar';
      stateText.textContent = 'Pronta para iniciar.';
    }
  }

  function render() {
    renderVan();
    renderHud();
    renderState();
  }

  function phoneValue(stop) {
    return stop.input.value.trim().replace(/[\s()\-]/g, '');
  }

  async function send(stop, phoneNumber) {
    const run = runId;
    try {
      const data = await request('demo/notices', { operationId: stop.operationId, phoneNumber });
      if (run !== runId) return;
      if (data?.status === 'QUEUED' || data?.status === 'ALREADY_QUEUED') setStatus(stop, 'sent', `Aviso enviado (${clock()})`);
      else setStatus(stop, 'failed', 'Falhou (resposta inesperada)');
    } catch (error) {
      if (run !== runId) return;
      const reason = failures[error.code] || (error.status ? 'não foi possível enviar' : 'sem conexão');
      setStatus(stop, 'failed', `Falhou (${reason})`);
    }
  }

  function enter(stop) {
    showToast(stop);
    const phoneNumber = phoneValue(stop);
    if (!phoneNumber) {
      setStatus(stop, 'local', 'Só na tela');
    } else if (!phonePattern.test(phoneNumber)) {
      setStatus(stop, 'failed', 'Falhou (telefone inválido)');
    } else {
      setStatus(stop, 'sending', 'Enviando…');
      send(stop, phoneNumber);
    }
  }

  function checkStops() {
    const { x, y } = pointAt(distance);
    for (const stop of stops) {
      if (stop.state === 'waiting' && Math.hypot(x - stop.x, y - stop.y) <= radiusUnits) enter(stop);
    }
  }

  function step(now) {
    const elapsed = Math.min(Math.max((now - lastTime) / 1000, 0), 0.25);
    lastTime = now;
    distance = Math.min(routeLength, distance + routeLength / Number(durationSelect.value) * elapsed);
    checkStops();
    if (distance >= routeLength) {
      running = false;
      finished = true;
      render();
      return;
    }
    render();
    frame = requestAnimationFrame(step);
  }

  function start() {
    running = true;
    started = true;
    lastTime = performance.now();
    frame = requestAnimationFrame(step);
    renderState();
  }

  function pause() {
    running = false;
    cancelAnimationFrame(frame);
    renderState();
  }

  function reset() {
    cancelAnimationFrame(frame);
    runId++;
    running = false;
    started = false;
    finished = false;
    distance = 0;
    hideToast();
    for (const stop of stops) {
      stop.operationId = crypto.randomUUID();
      setStatus(stop, 'waiting', 'Aguardando');
    }
    render();
  }

  function resetTeamMap() {
    for (const stop of stops) stop.input.value = '';
    durationSelect.value = '90';
    reset();
  }

  toggleButton.addEventListener('click', () => {
    if (running) {
      pause();
      return;
    }
    if (finished) reset();
    start();
  });
  resetButton.addEventListener('click', reset);
  window.resetTeamMap = resetTeamMap;
  drawMap();
  drawStopRows();
  reset();
})();

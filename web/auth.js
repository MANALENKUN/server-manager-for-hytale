(() => {
  'use strict';

  const $ = (id) => document.getElementById(id);
  let info = {
    hasDevices: false,
    hasPasskeyDevices: false,
    hasPasscodeDevices: false,
    pairingOpen: false,
    isSecure: false,
    hostIsIp: false,
    webAuthnSupported: false,
    dnsHint: '',
    port: 18761
  };
  let regMethod = 'passkey';

  function showErr(msg) {
    $('err-box').textContent = msg;
    $('err-box').hidden = false;
    $('ok-box').hidden = true;
  }

  function showOk(msg) {
    $('ok-box').textContent = msg;
    $('ok-box').hidden = false;
    $('err-box').hidden = true;
  }

  function clearMsgs() {
    $('err-box').hidden = true;
    $('ok-box').hidden = true;
  }

  async function api(path, body) {
    const o = { method: body !== undefined ? 'POST' : 'GET', headers: {} };
    if (body !== undefined) {
      o.body = JSON.stringify(body);
      o.headers['Content-Type'] = 'application/json';
    }
    const res = await fetch(path, o);
    let data = null;
    try { data = await res.json(); } catch (e) { data = null; }
    if (!res.ok) throw new Error((data && data.error) || ('HTTP ' + res.status));
    return data;
  }

  function b64UrlToBuf(str) {
    let b64 = str.replace(/-/g, '+').replace(/_/g, '/');
    while (b64.length % 4) b64 += '=';
    const bin = atob(b64);
    const arr = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
    return arr.buffer;
  }

  function bufToB64Url(buf) {
    const bytes = new Uint8Array(buf);
    let bin = '';
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
  }

  function guessDeviceName() {
    const ua = navigator.userAgent || '';
    let os = 'PC';
    if (/Windows/i.test(ua)) os = 'Windows';
    else if (/Macintosh|Mac OS/i.test(ua)) os = 'Mac';
    else if (/iPhone|iPad/i.test(ua)) os = 'iOS';
    else if (/Android/i.test(ua)) os = 'Android';
    else if (/Linux/i.test(ua)) os = 'Linux';
    let br = 'Browser';
    if (/Edg\//i.test(ua)) br = 'Edge';
    else if (/Chrome\//i.test(ua)) br = 'Chrome';
    else if (/Firefox\//i.test(ua)) br = 'Firefox';
    else if (/Safari\//i.test(ua)) br = 'Safari';
    return os + ' ' + br;
  }

  function setTab(name) {
    clearMsgs();
    const isReg = name === 'register';
    $('tab-login').classList.toggle('is-active', !isReg);
    $('tab-login').setAttribute('aria-selected', String(!isReg));
    $('tab-register').classList.toggle('is-active', isReg);
    $('tab-register').setAttribute('aria-selected', String(isReg));
    $('view-login').hidden = isReg;
    $('view-register').hidden = !isReg;
  }

  function setRegMethod(m) {
    regMethod = m === 'passcode' ? 'passcode' : 'passkey';
    $('reg-m-passkey').classList.toggle('is-active', regMethod === 'passkey');
    $('reg-m-passcode').classList.toggle('is-active', regMethod === 'passcode');
    $('reg-passkey-note').hidden = regMethod !== 'passkey';
    $('reg-passcode-fields').hidden = regMethod !== 'passcode';
    $('reg-passcode').required = regMethod === 'passcode';
    $('reg-passcode-confirm').required = regMethod === 'passcode';
  }

  function applyInfo() {
    const canWebAuthn = !!(info.webAuthnSupported && window.PublicKeyCredential && navigator.credentials);
    const notice = $('env-notice');
    if (!info.isSecure) {
      notice.textContent = '非HTTPS接続のためパスキーは無効です。代替パスコードでの登録・ログインをご利用ください。';
      notice.hidden = false;
    } else if (info.hostIsIp) {
      const hintUrl = info.dnsHint ? ('https://' + info.dnsHint + ':' + info.port) : 'ホスト名 (.local 等)';
      notice.textContent = 'IPアドレス接続ではブラウザ仕様上パスキーが使用できません。パスキーを使う場合は ' + hintUrl + ' で開き、証明書を信頼登録してください（このままでも代替パスコードが利用できます）。';
      notice.hidden = false;
    } else {
      notice.hidden = true;
    }

    $('login-no-devices').hidden = info.hasDevices;
    const showPk = info.hasPasskeyDevices && canWebAuthn;
    const showPc = info.hasPasscodeDevices;
    $('login-passkey-box').hidden = !showPk;
    $('form-passcode-login').hidden = !showPc;
    $('login-divider').hidden = !(showPk && showPc);

    if (!showPk && info.hasPasskeyDevices && !canWebAuthn && !showPc) {
      $('login-no-devices').hidden = false;
      $('login-no-devices').querySelector('strong').textContent = '現在の接続URLではパスキーが使えません';
      $('login-no-devices').querySelector('p').textContent = 'パスキーを登録したホスト名 (.local 等) と信頼済みHTTPS接続からアクセスするか、現地PCでコードを発行して代替パスコード端末を追加してください。';
    }

    const savedName = localStorage.getItem('hsm.remoteDeviceName') || '';
    if (savedName && !$('login-device-name').value) {
      $('login-device-name').value = savedName;
    }
    if (!$('reg-device-name').value) {
      $('reg-device-name').value = savedName || guessDeviceName();
    }

    $('reg-pairing-closed').hidden = info.pairingOpen;
    $('reg-m-passkey').disabled = !canWebAuthn;
    if (!canWebAuthn) {
      setRegMethod('passcode');
    }

    if (!info.hasDevices && info.pairingOpen) {
      setTab('register');
    }
  }

  async function refreshInfo() {
    try {
      info = await api('/api/remote/info');
      applyInfo();
    } catch (e) {
      showErr(e.message);
    }
  }

  async function doPasskeyLogin() {
    clearMsgs();
    const btn = $('btn-passkey-login');
    btn.disabled = true;
    try {
      const opts = await api('/api/remote/login/options', {});
      const challenge = opts.challenge;
      const pk = {
        challenge: b64UrlToBuf(challenge),
        rpId: opts.rpId,
        timeout: opts.timeout || 120000,
        userVerification: opts.userVerification || 'preferred',
        allowCredentials: (opts.allowCredentials || []).map((c) => ({
          type: 'public-key',
          id: b64UrlToBuf(c.id)
        }))
      };
      const cred = await navigator.credentials.get({ publicKey: pk });
      if (!cred) throw new Error('パスキー認証がキャンセルされました');
      const r = await api('/api/remote/login/verify', {
        challenge,
        credentialId: bufToB64Url(cred.rawId),
        clientDataJSON: bufToB64Url(cred.response.clientDataJSON),
        authenticatorData: bufToB64Url(cred.response.authenticatorData),
        signature: bufToB64Url(cred.response.signature)
      });
      localStorage.setItem('hsm.remoteDeviceName', r.deviceName || '');
      showOk('ログイン成功。移動します…');
      location.replace('/');
    } catch (e) {
      showErr(formatWebAuthnError(e, false));
    } finally {
      btn.disabled = false;
    }
  }

  async function doPasscodeLogin(ev) {
    ev.preventDefault();
    clearMsgs();
    const btn = $('btn-passcode-login');
    btn.disabled = true;
    try {
      const deviceName = $('login-device-name').value.trim();
      const passcode = $('login-passcode').value;
      const r = await api('/api/remote/login/passcode', { deviceName, passcode });
      localStorage.setItem('hsm.remoteDeviceName', r.deviceName || deviceName);
      showOk('ログイン成功。移動します…');
      location.replace('/');
    } catch (e) {
      showErr(e.message);
    } finally {
      btn.disabled = false;
    }
  }

  async function doRegister(ev) {
    ev.preventDefault();
    clearMsgs();
    const code = $('reg-code').value.trim();
    const deviceName = $('reg-device-name').value.trim();
    if (!code || !deviceName) {
      showErr('登録コードと端末名を入力してください');
      return;
    }
    const btn = $('btn-register-submit');
    btn.disabled = true;
    try {
      if (regMethod === 'passcode') {
        const p1 = $('reg-passcode').value;
        const p2 = $('reg-passcode-confirm').value;
        if (p1.length < 8) throw new Error('パスコードは 8 文字以上で入力してください');
        if (p1 !== p2) throw new Error('確認用パスコードが一致しません');
        const r = await api('/api/remote/register/passcode', { code, deviceName, passcode: p1 });
        localStorage.setItem('hsm.remoteDeviceName', r.deviceName || deviceName);
        showOk('端末を登録しました。移動します…');
        location.replace('/');
        return;
      }

      const opts = await api('/api/remote/register/options', { code, deviceName });
      const challenge = opts.challenge;
      const pk = {
        rp: opts.rp,
        user: {
          id: b64UrlToBuf(opts.user.id),
          name: opts.user.name,
          displayName: opts.user.displayName
        },
        challenge: b64UrlToBuf(challenge),
        pubKeyCredParams: opts.pubKeyCredParams,
        timeout: opts.timeout || 120000,
        attestation: opts.attestation || 'none',
        authenticatorSelection: opts.authenticatorSelection,
        excludeCredentials: (opts.excludeCredentials || []).map((c) => ({
          type: 'public-key',
          id: b64UrlToBuf(c.id)
        }))
      };
      const cred = await navigator.credentials.create({ publicKey: pk });
      if (!cred) throw new Error('パスキー作成がキャンセルされました');
      const r = await api('/api/remote/register/verify', {
        code,
        challenge,
        clientDataJSON: bufToB64Url(cred.response.clientDataJSON),
        attestationObject: bufToB64Url(cred.response.attestationObject)
      });
      localStorage.setItem('hsm.remoteDeviceName', r.deviceName || deviceName);
      showOk('パスキーを登録しました。移動します…');
      location.replace('/');
    } catch (e) {
      showErr(formatWebAuthnError(e, true));
    } finally {
      btn.disabled = false;
    }
  }

  function formatWebAuthnError(e, isReg) {
    const msg = e && e.message ? e.message : String(e);
    if (e && (e.name === 'SecurityError' || /TLS|certificate|invalid domain|not allowed/i.test(msg))) {
      if (isReg) {
        return 'パスキーがブラウザによりブロックされました (自己署名証明書が信頼されていないか非対応環境です)。現地画面から証明書 (.cer) をダウンロードして信頼登録するか、「代替パスコード」に切り替えて登録してください。';
      }
      return 'パスキー認証がブラウザによりブロックされました: ' + msg;
    }
    if (e && e.name === 'NotAllowedError') {
      return isReg
        ? 'パスキー作成がキャンセルされたか、証明書が信頼されていないためブロックされました。代替パスコードでの登録も利用できます。'
        : 'パスキー認証がキャンセルまたはタイムアウトしました。';
    }
    if (e && e.name === 'InvalidStateError') {
      return 'この端末のパスキーは既に登録済みです。ログインタブからお試しください。';
    }
    return msg;
  }

  $('tab-login').addEventListener('click', () => setTab('login'));
  $('tab-register').addEventListener('click', () => setTab('register'));
  $('reg-m-passkey').addEventListener('click', () => {
    if (!$('reg-m-passkey').disabled) setRegMethod('passkey');
  });
  $('reg-m-passcode').addEventListener('click', () => setRegMethod('passcode'));
  $('btn-passkey-login').addEventListener('click', doPasskeyLogin);
  $('form-passcode-login').addEventListener('submit', doPasscodeLogin);
  $('form-register').addEventListener('submit', doRegister);

  refreshInfo();
})();

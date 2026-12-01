<script def>
{
  "navigationBarTitleText": "双端 IMU"
}
</script>

<script setup>
export default {
  data: {
    gState: '启动中',
    gAcc: '--',
    gGyr: '--',
    gAtt: '--',
    gMag: '--',
    pState: '未订阅',
    pAcc: '--',
    pGyr: '--',
    pAtt: '--',
    pMag: '--'
  },

  onLoad: function () {
    this._alive = true;
    this._bootAt = Date.now();
    this._gAt = 0;
    this._pAt = 0;
    this._pSeq = 0;
    this._pErr = '';
    this._acTs = -1;
    this._gyTs = -1;
    this._orTs = -1;
    this._gN = 0;
    this._pN = 0;
    this._gHz = 0;
    this._pHz = 0;
    this._hzT = Date.now();
    this.bootSensors();
    this.subPhone();
    this.startTimers();
  },

  onShow: function () {
    if (this._alive) { return; }
    this._alive = true;
    this._bootAt = Date.now();
    this._gN = 0;
    this._pN = 0;
    this._gHz = 0;
    this._pHz = 0;
    this._hzT = Date.now();
    this.bootSensors();
    this.subPhone();
    this.startTimers();
  },

  // ---------- 眼镜 IMU：宿主传感器（页面跑在眼镜上时即眼镜本地 IMU） ----------
  bootSensors: function () {
    try {
      this.ac = new Accelerometer({ frequency: 20 });
      this.ac.start();
    } catch (e) { this.ac = null; }
    try {
      this.gy = new Gyroscope({ frequency: 20 });
      this.gy.start();
    } catch (e) { this.gy = null; }
    try {
      this.orient = new AbsoluteOrientationSensor({ frequency: 20 });
      this.orient.start();
    } catch (e) { this.orient = null; }
  },

  // ---------- 手机 IMU：control_phone_motion 下行帧流（5Hz） ----------
  subPhone: function () {
    if (!this._alive) { return; }
    var self = this;
    if (!globalThis.Lab || typeof globalThis.Lab.callTool !== 'function') {
      this.setData({ pState: '无 Lab 桥' });
      return;
    }
    globalThis.Lab.callTool(
      'control_phone_motion',
      { action: 'start', rateHz: 20, owner: 'dualimu' },
      function (r, e) {
        if (e) { self._pErr = String(e); self.setData({ pState: '订阅失败' }); }
        else { self._pErr = ''; }
      }
    );
  },

  startTimers: function () {
    var self = this;
    if (this._tick) { clearInterval(this._tick); }
    this._tick = setInterval(function () { self.tick(); }, 50);
    if (this._renew) { clearInterval(this._renew); }
    // 租约 60s，30s 续租一次；onHide 会正常退订
    this._renew = setInterval(function () { self.subPhone(); }, 30000);
  },

  // ---------- 渲染循环 ----------
  tick: function () {
    if (!this._alive) { return; }
    var now = Date.now();
    var booted = (now - this._bootAt) > 3000;
    var d = {};
    var moved = false;

    var a = this.ac;
    if (a && this.has(a) && typeof a.x === 'number') {
      if (a.timestamp !== this._acTs) { this._acTs = a.timestamp; this._gAt = now; moved = true; }
      d.gAcc = this.f2(a.x) + '  ' + this.f2(a.y) + '  ' + this.f2(a.z);
      d.gMag = this.f2(this.norm3(a.x, a.y, a.z));
    } else if (booted && this._acTs < 0) {
      d.gAcc = '不可用';
    }

    var g = this.gy;
    if (g && this.has(g) && typeof g.x === 'number') {
      if (g.timestamp !== this._gyTs) { this._gyTs = g.timestamp; this._gAt = now; moved = true; }
      d.gGyr = this.f2(g.x) + '  ' + this.f2(g.y) + '  ' + this.f2(g.z);
    } else if (booted && this._gyTs < 0) {
      d.gGyr = '不可用';
    }

    var o = this.orient;
    if (o && this.has(o) && o.quaternion) {
      if (o.timestamp !== this._orTs) { this._orTs = o.timestamp; this._gAt = now; moved = true; }
      var q = o.quaternion;
      var e = this.qEuler(q[0], q[1], q[2], q[3]);
      d.gAtt = 'P' + this.f1(e[0]) + '  Y' + this.f1(e[1]) + '  R' + this.f1(e[2]);
    } else if (booted && this._orTs < 0) {
      d.gAtt = '无旋转向量';
    }

    if (moved) { this._gN++; }
    var elapsed = now - this._hzT;
    if (elapsed >= 1000) {
      this._gHz = Math.round(this._gN * 1000 / elapsed);
      this._pHz = Math.round(this._pN * 1000 / elapsed);
      this._gN = 0;
      this._pN = 0;
      this._hzT = now;
    }

    d.gState = this._gAt
      ? ((now - this._gAt) < 1000 ? ('LIVE ' + this._gHz + 'Hz') : '断流')
      : '等待';

    if (this._pAt) {
      d.pState = (now - this._pAt) < 1000
        ? ('LIVE ' + this._pHz + 'Hz #' + this._pSeq)
        : '断流';
    } else if (this._pErr) {
      d.pState = '订阅失败';
    } else {
      d.pState = '等待帧';
    }

    this.setData(d);
  },

  // ---------- 手机帧 ----------
  onMessage: function (e) {
    var m = (e && e.data) ? e.data : e;
    if (typeof m === 'string') {
      try { m = JSON.parse(m); } catch (err) { return; }
    }
    if (globalThis.Lab && globalThis.Lab.onHostMessage(e)) { return; }
    if (m && m.type === 'phoneMotion') { this.onFrames(m); }
  },

  onFrames: function (m) {
    var frames = m.frames || [];
    var f = frames.length ? frames[frames.length - 1] : null;
    if (!f) { return; }
    this._pAt = Date.now();
    this._pN++;
    if (m.seq) { this._pSeq = m.seq; }
    var d = {};
    if (typeof f.ax === 'number') {
      d.pAcc = this.f2(f.ax) + '  ' + this.f2(f.ay) + '  ' + this.f2(f.az);
      d.pMag = this.f2(this.norm3(f.ax, f.ay, f.az));
    } else {
      d.pAcc = '不可用';
    }
    d.pGyr = f.hasGyro
      ? (this.f2(f.gx) + '  ' + this.f2(f.gy) + '  ' + this.f2(f.gz))
      : '本机无陀螺仪';
    if (f.hasRotation) {
      var e = this.qEuler(f.qx, f.qy, f.qz, f.qw);
      d.pAtt = 'P' + this.f1(e[0]) + '  Y' + this.f1(e[1]) + '  R' + this.f1(e[2]);
    } else {
      d.pAtt = '无旋转向量';
    }
    this.setData(d);
  },

  // ---------- 小工具 ----------
  // 引擎若未暴露 hasReading，就退化为「有数值即有效」
  has: function (s) {
    if (!s) { return false; }
    if (typeof s.hasReading === 'undefined') { return true; }
    return !!s.hasReading;
  },

  f2: function (v) {
    if (v === null || v === undefined || !isFinite(v)) { return '--'; }
    return Number(v).toFixed(2);
  },

  f1: function (v) {
    if (v === null || v === undefined || !isFinite(v)) { return '--'; }
    return Number(v).toFixed(0);
  },

  norm3: function (x, y, z) {
    return Math.sqrt(x * x + y * y + z * z);
  },

  // 四元数 (x,y,z,w) → 欧拉角 [pitch, yaw, roll]（度）
  qEuler: function (x, y, z, w) {
    var sp = 2 * (w * y - z * x);
    if (sp > 1) { sp = 1; }
    if (sp < -1) { sp = -1; }
    var pitch = Math.asin(sp);
    var roll = Math.atan2(2 * (w * x + y * z), 1 - 2 * (x * x + y * y));
    var yaw = Math.atan2(2 * (w * z + x * y), 1 - 2 * (y * y + z * z));
    var k = 180 / Math.PI;
    return [pitch * k, yaw * k, roll * k];
  },

  shutdown: function () {
    this._alive = false;
    if (this._tick) { clearInterval(this._tick); this._tick = null; }
    if (this._renew) { clearInterval(this._renew); this._renew = null; }
    try { if (this.ac) { this.ac.stop(); } } catch (e) {}
    try { if (this.gy) { this.gy.stop(); } } catch (e) {}
    try { if (this.orient) { this.orient.stop(); } } catch (e) {}
    if (globalThis.Lab && typeof globalThis.Lab.callTool === 'function') {
      globalThis.Lab.callTool('control_phone_motion', { action: 'stop', owner: 'dualimu' }, function () {});
    }
  },

  onHide: function () { this.shutdown(); },
  onUnload: function () { this.shutdown(); }
};
</script>

<page>
  <view class="hd">
    <text class="ht">双端 IMU</text>
    <text class="hs">上 眼镜 / 下 手机</text>
  </view>

  <view class="pn">
    <view class="pt">
      <text class="pn-t">眼镜 IMU</text>
      <text class="pn-s">{{ gState }}</text>
    </view>
    <view class="rw"><text class="lb">ACC</text><text class="vl">{{ gAcc }}</text></view>
    <view class="rw"><text class="lb">GYR</text><text class="vl">{{ gGyr }}</text></view>
    <view class="rw"><text class="lb">ATT</text><text class="vl sm">{{ gAtt }}</text></view>
    <view class="rw"><text class="lb">|A|</text><text class="vl sm">{{ gMag }}</text></view>
  </view>

  <view class="pn">
    <view class="pt">
      <text class="pn-t">手机 IMU</text>
      <text class="pn-s">{{ pState }}</text>
    </view>
    <view class="rw"><text class="lb">ACC</text><text class="vl">{{ pAcc }}</text></view>
    <view class="rw"><text class="lb">GYR</text><text class="vl">{{ pGyr }}</text></view>
    <view class="rw"><text class="lb">ATT</text><text class="vl sm">{{ pAtt }}</text></view>
    <view class="rw"><text class="lb">|A|</text><text class="vl sm">{{ pMag }}</text></view>
  </view>

  <view class="ft"><text class="ft-t">眼镜=宿主传感器 · 手机=20Hz 下行帧</text></view>
</page>

<style>
page {
  width: 450px;
  height: 400px;
  background-color: #000000FF;
  display: flex;
  flex-direction: column;
  box-sizing: border-box;
  padding: 5px 12px;
  overflow: hidden;
  color: #40ff5e;
  font-family: monospace;
}
.hd {
  display: flex;
  justify-content: space-between;
  align-items: flex-end;
  border-bottom: 1px solid rgba(64, 255, 94, 0.34);
  padding-bottom: 2px;
}
.ht { font-size: 15px; letter-spacing: 2px; color: #40ff5e; }
.hs { font-size: 10px; color: rgba(64, 255, 94, 0.7); }
.pn {
  flex: 1;
  display: flex;
  flex-direction: column;
  justify-content: space-around;
  border: 1px solid rgba(64, 255, 94, 0.28);
  padding: 2px 9px;
  margin-top: 5px;
}
.pt {
  display: flex;
  justify-content: space-between;
  align-items: center;
  border-bottom: 1px solid rgba(64, 255, 94, 0.16);
  padding-bottom: 1px;
}
.pn-t { font-size: 12px; letter-spacing: 1px; color: #40ff5e; }
.pn-s { font-size: 10px; color: rgba(64, 255, 94, 0.74); }
.rw {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
}
.lb { font-size: 10px; color: rgba(64, 255, 94, 0.66); }
.vl { font-size: 13px; letter-spacing: 1px; color: #40ff5e; }
.sm { font-size: 11px; color: rgba(64, 255, 94, 0.88); }
.ft {
  display: flex;
  justify-content: flex-end;
  padding-top: 2px;
}
.ft-t { font-size: 9px; color: rgba(64, 255, 94, 0.5); }
</style>

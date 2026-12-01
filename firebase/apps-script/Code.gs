/**
 * Spreadsheet pembeli flooww.
 *
 * Pasang: Google Sheet baru > Extensions > Apps Script > tempel kode ini > ganti SECRET dan isi FIREBASE_URL & DB_SECRET
 * (Project Settings > Script properties, atau langsung ubah konstanta di bawah) > Deploy > New deployment > Web app
 *   Execute as: Me, Who has access: Anyone > salin URL web app ke flow admin (tab Lainnya).
 * Lalu Triggers (ikon jam) > Add trigger > fungsi syncStatus > Time-driven > Minutes timer > Every 5 minutes.
 */
var SECRET = 'GANTI-KATA-RAHASIA';
var FIREBASE_URL = 'https://NAMA-default-rtdb.REGION.firebasedatabase.app'; // sama dengan FLOOWW_DB_URL
var DB_SECRET = 'GANTI-RAHASIA-DATABASE';
var HEAD = ['ID', 'Nama', 'HP', 'Sekolah', 'Kelas', 'Kode perangkat', 'PIN', 'PIN berlaku sampai', 'Status', 'Aktif pada', 'Terbit', 'Lisensi habis', 'Versi maks'];

function sheet_() {
  var sh = SpreadsheetApp.getActiveSpreadsheet().getSheets()[0];
  if (sh.getLastRow() === 0) sh.appendRow(HEAD);
  return sh;
}

function fmt_(ms) { return ms ? Utilities.formatDate(new Date(ms), 'Asia/Makassar', 'yyyy-MM-dd HH:mm') : ''; }

function doPost(e) {
  var lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    var d = JSON.parse(e.postData.contents);
    if (d.secret !== SECRET) return out_({ ok: false, error: 'secret' });
    if (d.action !== 'upsert') return out_({ ok: false, error: 'action' });
    var sh = sheet_();
    var ids = sh.getLastRow() > 1 ? sh.getRange(2, 1, sh.getLastRow() - 1, 1).getValues() : [];
    var row = -1;
    for (var i = 0; i < ids.length; i++) if (ids[i][0] === d.id) { row = i + 2; break; }
    var vals = [d.id, d.name, "'" + d.phone, d.school, d.cls, d.device, d.pin, fmt_(d.pinExp),
      d.pin ? 'menunggu' : '', '', fmt_(d.issued), d.expires ? fmt_(d.expires) : 'tanpa batas', d.maxV];
    if (row < 0) sh.appendRow(vals);
    else {
      // jangan timpa status/aktif bila PIN sama
      var old = sh.getRange(row, 1, 1, HEAD.length).getValues()[0];
      if (old[6] === d.pin) { vals[8] = old[8]; vals[9] = old[9]; }
      sh.getRange(row, 1, 1, HEAD.length).setValues([vals]);
    }
    return out_({ ok: true });
  } catch (err) {
    return out_({ ok: false, error: String(err) });
  } finally {
    lock.releaseLock();
  }
}

function out_(o) { return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON); }

/** Dijalankan tiap beberapa menit: baca status PIN dari Firebase, tulis "aktif" / "kedaluwarsa" di sheet. */
function syncStatus() {
  var sh = sheet_();
  var n = sh.getLastRow() - 1;
  if (n < 1) return;
  var data = sh.getRange(2, 1, n, HEAD.length).getValues();
  var now = Date.now();
  for (var i = 0; i < n; i++) {
    var pin = data[i][6];
    if (!pin || data[i][8] === 'aktif') continue;
    var r = UrlFetchApp.fetch(FIREBASE_URL + '/pin/' + pin + '.json?auth=' + encodeURIComponent(DB_SECRET), { muteHttpExceptions: true });
    if (r.getResponseCode() !== 200) continue;
    var o = JSON.parse(r.getContentText());
    var st;
    if (!o) st = 'diganti';
    else if (o.status === 'aktif') { st = 'aktif'; sh.getRange(i + 2, 10).setValue(fmt_(o.activatedAt)); }
    else st = now > o.exp ? 'kedaluwarsa' : 'menunggu';
    sh.getRange(i + 2, 9).setValue(st);
  }
}

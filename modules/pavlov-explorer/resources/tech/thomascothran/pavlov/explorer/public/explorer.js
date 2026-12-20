// Small conveniences for the Pavlov Explorer pages. Navigation itself is
// plain links; nothing here is needed to move through a program.
(function () {
  // Keep opened bthreads open from one position to the next.
  var KEY = "pavlov-explorer:open", open;
  try { open = JSON.parse(sessionStorage.getItem(KEY)) || {}; } catch (e) { open = {}; }
  document.querySelectorAll("details[data-keep]").forEach(function (d) {
    if (open[d.dataset.keep]) d.open = true;
    d.addEventListener("toggle", function () {
      open[d.dataset.keep] = d.open;
      try { sessionStorage.setItem(KEY, JSON.stringify(open)); } catch (e) {}
    });
  });

  // Keep the bthread view scrolled where it was.
  var drawer = document.querySelector(".drawer"), SCROLL = "pavlov-explorer:drawer-scroll";
  if (drawer) {
    drawer.scrollTop = Number(sessionStorage.getItem(SCROLL)) || 0;
    drawer.addEventListener("scroll", function () { sessionStorage.setItem(SCROLL, drawer.scrollTop); });
  }

  // Keep the current step of a long trace in view.
  var here = document.querySelector(".trail > li.here");
  if (here) here.scrollIntoView({ block: "nearest" });

  document.addEventListener("click", function (ev) {
    var t = ev.target.closest("[data-dialog],[data-close],[data-copy]");
    if (!t) {
      if (ev.target.tagName === "DIALOG") ev.target.close();
      return;
    }
    if (t.dataset.dialog) {
      var dlg = document.getElementById(t.dataset.dialog);
      dlg.showModal();
      var filter = dlg.querySelector("[data-filter]");
      if (filter) { filter.value = ""; filter.dispatchEvent(new Event("input")); filter.focus(); }
    } else if (t.dataset.close !== undefined) {
      t.closest("dialog").close();
    } else if (t.dataset.copy !== undefined) {
      if (navigator.clipboard) navigator.clipboard.writeText(location.href).catch(function () {});
      var toast = document.createElement("div");
      toast.className = "toast";
      toast.textContent = "Link copied";
      document.body.appendChild(toast);
      setTimeout(function () { toast.remove(); }, 1400);
    }
  });

  document.querySelectorAll("[data-filter]").forEach(function (input) {
    var root = document.getElementById(input.dataset.filter);
    if (!root) return;
    input.addEventListener("input", function () {
      var q = input.value.trim().toLowerCase();
      root.querySelectorAll("[data-jump-item]").forEach(function (el) {
        el.hidden = Boolean(q && el.dataset.jumpItem.indexOf(q) === -1);
      });
      root.querySelectorAll("[data-jump-group]").forEach(function (group) {
        var items = group.querySelectorAll("[data-jump-item]");
        if (!items.length) { group.hidden = Boolean(q); return; }
        group.hidden = Boolean(q && !group.querySelector("[data-jump-item]:not([hidden])"));
      });
    });
  });
})();

(() => {
  "use strict";

  const header = document.querySelector(".site-header");
  const toggle = document.querySelector(".nav-toggle");
  const nav = document.getElementById("nav");
  const reduceMotion = window.matchMedia("(prefers-reduced-motion: reduce)").matches;

  /* Header state */
  const onScroll = () => {
    if (!header) return;
    header.classList.toggle("scrolled", window.scrollY > 8);
  };
  onScroll();
  window.addEventListener("scroll", onScroll, { passive: true });

  /* Mobile navigation */
  const setNav = (open) => {
    if (!header || !toggle) return;
    header.classList.toggle("nav-open", open);
    toggle.setAttribute("aria-expanded", String(open));
    toggle.setAttribute("aria-label", open ? "关闭导航" : "打开导航");
  };

  if (toggle) {
    toggle.addEventListener("click", () => {
      setNav(!header.classList.contains("nav-open"));
    });
  }

  if (nav) {
    nav.querySelectorAll("a").forEach((link) => {
      link.addEventListener("click", () => setNav(false));
    });
  }

  document.addEventListener("keydown", (event) => {
    if (event.key === "Escape") setNav(false);
  });

  document.addEventListener("click", (event) => {
    if (!header || !header.classList.contains("nav-open")) return;
    if (!header.contains(event.target)) setNav(false);
  });

  window.addEventListener("resize", () => {
    if (window.innerWidth > 860) setNav(false);
  });

  /* Scroll reveal */
  const revealItems = Array.from(document.querySelectorAll(".reveal"));

  if (!("IntersectionObserver" in window) || reduceMotion) {
    revealItems.forEach((item) => item.classList.add("is-visible"));
  } else {
    const observer = new IntersectionObserver(
      (entries) => {
        entries.forEach((entry) => {
          if (!entry.isIntersecting) return;
          entry.target.classList.add("is-visible");
          observer.unobserve(entry.target);
        });
      },
      { rootMargin: "0px 0px -8% 0px", threshold: 0.08 }
    );

    revealItems.forEach((item) => observer.observe(item));
  }

  /* Footer year */
  const year = document.querySelector("[data-year]");
  if (year) year.textContent = String(new Date().getFullYear());

  /* Keep version and APK size in sync with the latest GitHub release. The
     static markup is the fallback when the API is offline or rate-limited. */
  const formatSize = (bytes) => {
    if (!Number.isFinite(bytes) || bytes <= 0) return "";
    return `${Math.round(bytes / 1_000_000)} MB`;
  };

  const syncRelease = async () => {
    try {
      const response = await fetch(
        "https://api.github.com/repos/siazeyu/opencode-mobile/releases/latest",
        { headers: { Accept: "application/vnd.github+json" } }
      );
      if (!response.ok) return;
      const release = await response.json();

      const tag = typeof release.tag_name === "string" ? release.tag_name.trim() : "";
      if (tag) {
        const label = tag.startsWith("v") ? tag : `v${tag}`;
        document.querySelectorAll("[data-release-version]").forEach((el) => {
          el.textContent = label;
        });
      }

      if (typeof release.html_url === "string" && release.html_url) {
        document.querySelectorAll("[data-release-link]").forEach((el) => {
          el.href = release.html_url;
        });
      }

      const assets = Array.isArray(release.assets) ? release.assets : [];
      // A release must never advertise its support/debug APK: the release
      // asset is the one signed for upgrades and has debuggable=false.
      const apks = assets.filter((asset) => /\.apk$/i.test(asset.name || ""));
      const apk = apks.find((asset) => !/debug/i.test(asset.name || "")) || apks[0];
      const size = apk ? formatSize(apk.size) : "";
      if (size) {
        document.querySelectorAll("[data-apk-size]").forEach((el) => {
          el.textContent = size;
        });
      }
      if (apk && Number.isFinite(apk.size) && apk.size > 0) {
        document.querySelectorAll("[data-apk-size-mb]").forEach((el) => {
          el.textContent = String(Math.round(apk.size / 1_000_000));
        });
      }
    } catch (_) {
      /* Keep the static numbers. */
    }
  };

  syncRelease();
})();

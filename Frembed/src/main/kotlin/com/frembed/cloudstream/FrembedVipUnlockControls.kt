package com.frembed.cloudstream

/**
 * Identify the primary action by its relationship with the unlock card's progress
 * indicator, not by a list of translated or themed button labels. This exact
 * selector is shared between the main page and the secondary VIP page.
 *
 * JS returns an element reference only inside the WebView; Kotlin only receives
 * diagnostic strings. It never clicks a random navigation link or form control.
 */
internal object FrembedVipUnlockControls {
    val selectorJs: String = """
      const frembedVipFindUnlock = () => {
        const normalized = value => String(value || '').normalize('NFD')
          .replace(/[\u0300-\u036f]/g, '').toLowerCase().replace(/\s+/g,' ').trim();
        const isVisible = element => {
          if (!element || element.disabled || element.getAttribute('aria-disabled') === 'true') return false;
          const box = element.getBoundingClientRect();
          if (box.width <= 4 || box.height <= 4) return false;
          const style = getComputedStyle(element);
          return style.display !== 'none' && style.visibility !== 'hidden' && style.opacity !== '0';
        };
        const buttons = [...document.querySelectorAll('button,[role="button"],input[type="button"],input[type="submit"]')]
          .filter(isVisible);
        // A terminal control must take precedence over a previously visible CTA.
        const close = buttons.find(button => /\bfermer\b.*\bonglet\b/.test(
          normalized(button.textContent || button.getAttribute('aria-label') || '')));
        if (close) return {state:'done', element:close, reason:'terminal-control'};
        const labelledBars = [...document.querySelectorAll('[aria-label],[role="progressbar"]')]
          .filter(element => {
            if (!isVisible(element)) return false;
            const label = normalized(element.getAttribute('aria-label'));
            // No specific counter value is ever parsed or assumed.
            return /^\d+\s*(?:sur|of|\/)\s*\d+$/.test(label) ||
              (element.getAttribute('role') === 'progressbar' &&
               element.hasAttribute('aria-valuenow') && element.hasAttribute('aria-valuemax'));
          });
        // A theme might omit the accessibility label while keeping the same
        // segmented progress indicator. Detect its DOM structure and geometry.
        const segmentedBars = [...document.querySelectorAll('div')].filter(element => {
          if (!isVisible(element)) return false;
          const children = [...element.children];
          if (children.length < 2 || children.length > 10 ||
              !children.every(child => child.tagName === 'SPAN')) return false;
          const bar = element.getBoundingClientRect();
          if (bar.height > 18 || bar.width < 45) return false;
          return children.every(child => {
            const size = child.getBoundingClientRect();
            return size.height > 1 && size.height <= 16 && size.width >= 4;
          });
        });
        const bars = [...new Set([...labelledBars, ...segmentedBars])];
        const problems = [];
        for (const bar of bars) {
          // Move only as far as the smallest card containing the progress bar
          // and exactly one enabled CTA. Never search the entire document.
          let container = bar.parentElement;
          for (let depth = 0; container && depth < 6; depth++, container = container.parentElement) {
            const inside = buttons.filter(button => container.contains(button));
            if (!inside.length) continue;
            const visibleText = normalized(container.textContent || '');
            if (!visibleText.includes('vip') && !visibleText.includes('pub') && !visibleText.includes('clic')) {
              problems.push('progress-without-vip-context');
              break;
            }
            if (inside.length === 1) return {
              state:'ready', element:inside[0], reason:'unique-cta-near-progress',
              candidateCount:1, progressFound:true
            };
            problems.push('ambiguous-progress-card:' + inside.length);
            break;
          }
        }
        // Compatibility with a card that omits an aria-labelled progress bar:
        // only a *single* actionable button inside an explicit dialog/VIP card
        // is eligible. No generic click on the document's first button.
        const possibleCards = [...document.querySelectorAll('dialog,[role="dialog"],section,article')];
        for (const card of possibleCards) {
          if (!isVisible(card)) continue;
          const text = normalized(card.textContent || '');
          if (!text.includes('vip')) continue;
          const inside = buttons.filter(button => card.contains(button));
          if (inside.length === 1) return {
            state:'ready', element:inside[0], reason:'single-cta-vip-panel',
            candidateCount:1, progressFound:false
          };
        }
        return {
          state:'waiting', reason: problems[0] || (bars.length ? 'no-unique-cta' : 'no-progress-card'),
          candidateCount:buttons.length, progressFound:bars.length > 0
        };
      };
    """.trimIndent()
}

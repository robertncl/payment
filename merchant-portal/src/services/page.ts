import { useEffect } from 'react';

const APP = 'PayLab merchant portal';

/** Names the page in the tab, history and screen-reader announcements (WCAG 2.4.2). */
export function usePageTitle(title: string) {
  useEffect(() => {
    document.title = `${title} · ${APP}`;
    return () => {
      document.title = APP;
    };
  }, [title]);
}

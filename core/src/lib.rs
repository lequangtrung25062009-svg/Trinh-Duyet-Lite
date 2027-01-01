use rusqlite::Connection;
use std::{collections::{HashMap, HashSet}, sync::{Arc, Mutex, RwLock}};
uniffi::setup_scaffolding!();

#[derive(Default)]
struct Rules {
    block: HashMap<String, Vec<String>>, // domain -> path prefixes ("" = all)
    allow: HashSet<String>,
    css: Vec<(String, String)>, // (domain or "", selector)
}

fn host(url: &str) -> &str {
    let rest = url.split_once("://").map_or(url, |x| x.1);
    let auth = rest.split(['/', '?', '#']).next().unwrap_or("");
    let auth = auth.rsplit('@').next().unwrap_or("");
    auth.split(':').next().unwrap_or("")
}
fn suffixes(h: &str) -> impl Iterator<Item = &str> {
    std::iter::successors(Some(h), |s| s.split_once('.').map(|x| x.1))
}
fn site(h: &str) -> String {
    let p: Vec<&str> = h.rsplit('.').collect();
    let two = p.len() > 2 && p[0].len() == 2 && ["com", "net", "org", "co", "edu", "gov"].contains(&p[1]);
    p.iter().take(if two { 3 } else { 2 }).rev().cloned().collect::<Vec<_>>().join(".")
}

fn parse(text: &str) -> Rules {
    let mut r = Rules::default();
    for line in text.lines().map(str::trim) {
        if line.is_empty() || line.starts_with('!') || line.starts_with('[') { continue; }
        if let Some((d, s)) = line.split_once("##") {
            if s.contains('{') || s.contains(":-abp") || s.contains(":has-text") || s.starts_with('+') { continue; }
            if d.is_empty() { r.css.push((String::new(), s.into())); }
            else { for d in d.split(',').filter(|d| !d.starts_with('~')) { r.css.push((d.into(), s.into())); } }
            continue;
        }
        let (allow, line) = match line.strip_prefix("@@") { Some(l) => (true, l), None => (false, line) };
        let Some(rule) = line.strip_prefix("||") else { continue };
        let (rule, opt) = rule.split_once('$').unwrap_or((rule, ""));
        // Rules with unsupported options are skipped rather than over-blocking.
        if !(opt.is_empty() || opt == "third-party") || rule.contains('*') { continue; }
        let end = rule.find(['^', '/']).unwrap_or(rule.len());
        let (d, path) = rule.split_at(end);
        let path = path.trim_end_matches('^');
        if path.contains('^') || d.is_empty() { continue; }
        if allow { if path.is_empty() { r.allow.insert(d.into()); } }
        else {
            let key = if opt.is_empty() { d.to_string() } else { format!("3p:{d}") };
            r.block.entry(key).or_default().push(path.into());
        }
    }
    r
}

#[derive(uniffi::Record)]
pub struct Page { pub url: String, pub title: String }

#[derive(Debug, uniffi::Error)]
pub enum CoreError { Db { detail: String } }
impl std::fmt::Display for CoreError {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result { write!(f, "database error") }
}
impl std::error::Error for CoreError {}
impl From<rusqlite::Error> for CoreError {
    fn from(e: rusqlite::Error) -> Self { Self::Db { detail: e.to_string() } }
}

#[derive(uniffi::Object)]
pub struct Core { db: Mutex<Connection>, rules: RwLock<Rules> }

#[uniffi::export]
impl Core {
    #[uniffi::constructor]
    pub fn new(db_path: String) -> Result<Arc<Self>, CoreError> {
        let db = Connection::open(db_path)?;
        db.execute_batch("CREATE TABLE IF NOT EXISTS history(url TEXT PRIMARY KEY, title TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS bookmarks(url TEXT PRIMARY KEY, title TEXT NOT NULL);")?;
        Ok(Arc::new(Self { db: Mutex::new(db), rules: RwLock::default() }))
    }

    pub fn set_rules(&self, text: String) {
        let parsed = parse(&text);
        *self.rules.write().unwrap() = parsed;
    }

    pub fn should_block(&self, url: String, page_url: String) -> bool {
        let (h, page) = (host(&url).to_ascii_lowercase(), host(&page_url).to_ascii_lowercase());
        let r = self.rules.read().unwrap();
        if suffixes(&h).any(|d| r.allow.contains(d)) { return false; }
        let after = url.split_once("://").map_or("", |x| x.1);
        let path = after.find('/').map_or("", |i| &after[i..]);
        let third = !page.is_empty() && site(&h) != site(&page);
        let blocked = suffixes(&h).any(|d| {
            let hit = |k: &str| r.block.get(k).is_some_and(|v| v.iter().any(|p| path.starts_with(p.as_str())));
            hit(d) || (third && hit(&format!("3p:{d}")))
        });
        blocked
    }

    pub fn css_for(&self, page_url: String) -> String {
        let h = host(&page_url);
        let r = self.rules.read().unwrap();
        // Site-specific selectors first, so the cap only drops generic ones.
        let site_rules = r.css.iter().filter(|(d, _)| !d.is_empty() && suffixes(h).any(|s| s == d));
        site_rules.chain(r.css.iter().filter(|(d, _)| d.is_empty()))
            .take(6000)
            .map(|(_, s)| format!("{s}{{display:none!important}}\n"))
            .collect()
    }

    /// Address bar text -> URL (HTTPS by default, otherwise search).
    pub fn resolve(&self, input: String) -> String {
        let t = input.trim();
        if t.starts_with("https://") || t.starts_with("http://") { return t.into(); }
        let h = host(t);
        if !t.contains(char::is_whitespace) && h.contains('.') && !h.ends_with('.') {
            return format!("https://{t}");
        }
        let q: String = t.bytes().map(|b| {
            if b.is_ascii_alphanumeric() { (b as char).to_string() } else { format!("%{b:02X}") }
        }).collect();
        format!("https://duckduckgo.com/?q={q}")
    }

    pub fn visit(&self, url: String, title: String) -> Result<(), CoreError> {
        self.db.lock().unwrap().execute("INSERT OR REPLACE INTO history VALUES(?1,?2)", [url, title])?;
        Ok(())
    }
    pub fn toggle_bookmark(&self, url: String, title: String) -> Result<bool, CoreError> {
        let db = self.db.lock().unwrap();
        if db.execute("DELETE FROM bookmarks WHERE url=?1", [&url])? > 0 { return Ok(false); }
        db.execute("INSERT INTO bookmarks VALUES(?1,?2)", [url, title])?;
        Ok(true)
    }
    pub fn pages(&self, bookmarks: bool) -> Result<Vec<Page>, CoreError> {
        let table = if bookmarks { "bookmarks" } else { "history" };
        let db = self.db.lock().unwrap();
        let mut q = db.prepare(&format!("SELECT url,title FROM {table} ORDER BY rowid DESC LIMIT 200"))?;
        let rows = q.query_map([], |r| Ok(Page { url: r.get(0)?, title: r.get(1)? }))?;
        Ok(rows.collect::<Result<_, _>>()?)
    }
    pub fn clear_history(&self) -> Result<(), CoreError> {
        self.db.lock().unwrap().execute("DELETE FROM history", [])?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn works() {
        let c = Core::new(":memory:".into()).unwrap();
        c.set_rules("||ads.com^\n||t.net^$third-party\n||a.com/banner\n@@||ok.ads.com^\n##.ad\nx.com##.y".into());
        let b = |u: &str| c.should_block(u.into(), "https://news.com.vn/".into());
        assert!(b("https://s.ads.com/x") && b("https://t.net/p") && b("https://a.com/banner.png"));
        assert!(!b("https://ok.ads.com/x") && !b("https://a.com/logo") && !b("https://badads.com/"));
        assert!(!c.should_block("https://t.net/p".into(), "https://www.t.net/".into()));
        assert!(c.css_for("https://x.com/".into()).contains(".y"));
        assert!(!c.css_for("https://z.com/".into()).contains(".y"));
        assert_eq!(c.resolve("a.vn".into()), "https://a.vn");
        assert!(c.resolve("xin chào".into()).contains("?q=xin%20ch"));
        assert!(c.toggle_bookmark("u".into(), "t".into()).unwrap());
        assert_eq!(c.pages(true).unwrap().len(), 1);
    }
}

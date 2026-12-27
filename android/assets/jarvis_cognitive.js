/**
 * J.A.R.V.I.S. v4.0 NEURAL PRIME — Cognitive Correction & Intent Inference Engine
 *
 * - Fixes typos, text-speak shorthand, and Android SpeechRecognizer homophones
 * - Ranks multi-hypothesis ASR alternatives to recover what the user truly said
 * - Infers the user's underlying goal & next action even from messy/partial phrases
 * - Produces transparent assumption metadata (corrected query, confidence, goal, alternatives)
 */
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) {
    module.exports = api;
  }
  if (root) {
    root.JarvisCognitive = api;
  }
})(typeof window !== 'undefined' ? window : globalThis, function () {
  'use strict';

  const PHONETIC_MAP = {
    // Greetings & polite shorthand
    helo: 'hello', hlo: 'hello', hii: 'hi', heyya: 'hey', plz: 'please', pls: 'please',
    thx: 'thanks', thnx: 'thanks', ty: 'thanks', sry: 'sorry',
    // Wake word / persona mistakes
    javis: 'jarvis', jarves: 'jarvis', garvis: 'jarvis', charvis: 'jarvis', jaarvis: 'jarvis',
    jarvs: 'jarvis', jarviss: 'jarvis', jargis: 'jarvis',
    // Question / grammar typos
    wat: 'what', wht: 'what', wot: 'what', wats: 'what is', whts: 'what is', whats: 'what is',
    whos: 'who is', whoz: 'who is', whr: 'where', wher: 'where', whn: 'when', hw: 'how',
    abt: 'about', bcz: 'because', becoz: 'because', coz: 'because', wth: 'with',
    teh: 'the', hte: 'the', tje: 'the', nad: 'and', adn: 'and', u: 'you', ur: 'your', r: 'are',
    iz: 'is', dis: 'this', dat: 'that', da: 'the', pls: 'please', cnt: 'cannot', dnt: "don't",
    tomorow: 'tomorrow', tmrw: 'tomorrow', tomoro: 'tomorrow', yestarday: 'yesterday', ystrday: 'yesterday',
    tdy: 'today', tdyy: 'today', nite: 'night',
    // Core command verbs & nouns
    wether: 'weather', waether: 'weather', weathr: 'weather', weater: 'weather', wether: 'weather',
    temprature: 'temperature', tempature: 'temperature', temp: 'temperature',
    forcast: 'forecast', forecst: 'forecast',
    timmer: 'timer', tiemr: 'timer', timr: 'timer', tmer: 'timer',
    alrm: 'alarm', alram: 'alarm', alam: 'alarm',
    rember: 'remember', remembr: 'remember', rememebr: 'remember', remndr: 'reminder', remindr: 'reminder',
    breefing: 'briefing', breifing: 'briefing', brifing: 'briefing', brfing: 'briefing',
    newsfeed: 'news', hedlines: 'headlines', headlins: 'headlines', updat: 'update', updats: 'updates',
    serch: 'search', srch: 'search', saerch: 'search', seach: 'search', gogle: 'google', googl: 'google',
    reserch: 'research', resarch: 'research', reasearch: 'research', verfy: 'verify',
    explin: 'explain', explian: 'explain', expain: 'explain', expln: 'explain',
    summery: 'summary', sumary: 'summary', sumarize: 'summarize', summrize: 'summarize',
    defne: 'define', defin: 'define', definiton: 'definition', meanng: 'meaning',
    translet: 'translate', translte: 'translate', translat: 'translate', transalte: 'translate',
    calculater: 'calculate', calculat: 'calculate', calculte: 'calculate', clac: 'calc',
    currancy: 'currency', curency: 'currency', convrt: 'convert', cnvert: 'convert',
    doller: 'dollar', dolars: 'dollars', usd: 'usd', rupe: 'rupee', rupes: 'rupees', rupees: 'rupees',
    euro: 'euro', euros: 'euros', pouns: 'pounds',
    opn: 'open', opne: 'open', luanch: 'launch', lauch: 'launch', strat: 'start',
    camra: 'camera', camara: 'camera', cmra: 'camera', vison: 'vision', vsion: 'vision', vizion: 'vision',
    mesure: 'measure', measur: 'measure', mesur: 'measure', measre: 'measure',
    lenth: 'length', lenght: 'length', widht: 'width', hight: 'height', heigth: 'height',
    wight: 'weight', wieght: 'weight', weght: 'weight', hvy: 'heavy',
    dimenson: 'dimension', dimnsion: 'dimension',
    battry: 'battery', batery: 'battery', batry: 'battery',
    calender: 'calendar', calandar: 'calendar',
    messag: 'message', mesage: 'message', msg: 'message',
    whatsap: 'whatsapp', whtsapp: 'whatsapp', watsapp: 'whatsapp',
    yuotube: 'youtube', youtub: 'youtube', yotube: 'youtube', utube: 'youtube',
    spotfy: 'spotify', sptify: 'spotify',
    chrom: 'chrome', broser: 'browser', brower: 'browser',
    setings: 'settings', settngs: 'settings', seting: 'settings',
    bluetoth: 'bluetooth', wifi: 'wifi',
    navgate: 'navigate', navigat: 'navigate', directons: 'directions',
    cod: 'code', pythn: 'python', javscript: 'javascript',
    infomation: 'information', informaition: 'information', info: 'information',
    minuts: 'minutes', mints: 'minutes', mins: 'minutes', secnds: 'seconds', secs: 'seconds', hrs: 'hours',
    // Geography (India + major global hubs)
    coimbator: 'coimbatore', coimbtore: 'coimbatore', coimbotore: 'coimbatore', cbe: 'coimbatore',
    chenai: 'chennai', madras: 'chennai',
    banglor: 'bangalore', bangalor: 'bangalore', bengluru: 'bengaluru',
    mumba: 'mumbai', bombay: 'mumbai',
    deli: 'delhi', dehli: 'delhi',
    hyderbad: 'hyderabad', hydrabad: 'hyderabad',
    kolkatta: 'kolkata', kerala: 'kerala', kochi: 'kochi', cochin: 'kochi',
    maduri: 'madurai', trichy: 'tiruchirappalli', salem: 'salem',
    londn: 'london', tokoyo: 'tokyo', newyork: 'new york', dubai: 'dubai', singapor: 'singapore',
    // Science / common topics
    blck: 'black', hol: 'hole', quantm: 'quantum', phisics: 'physics', scince: 'science',
    histroy: 'history', geogrpahy: 'geography', astronmy: 'astronomy', artifical: 'artificial',
    inteligence: 'intelligence', robott: 'robot', computr: 'computer', phn: 'phone',
    vid: 'video', pic: 'picture', docter: 'doctor', helth: 'health', fitnes: 'fitness'
  };

  // Curated vocabulary for Damerau-Levenshtein distance matching (only high-value command/domain terms)
  const DOMAIN_VOCAB = [
    'weather', 'temperature', 'forecast', 'humidity', 'climate',
    'timer', 'alarm', 'reminder', 'schedule', 'calendar', 'clock', 'minutes', 'seconds', 'hours',
    'remember', 'notes', 'memory', 'recall', 'briefing', 'headlines', 'updates',
    'search', 'google', 'research', 'verify', 'website', 'browse', 'article', 'webpage',
    'explain', 'describe', 'summarize', 'summary', 'analyze', 'compare', 'define', 'definition', 'meaning',
    'translate', 'translation', 'pronounce', 'language',
    'calculate', 'compute', 'solve', 'average', 'median', 'percent', 'equation', 'quadratic',
    'convert', 'currency', 'dollar', 'rupee', 'pound', 'kilometers', 'meters', 'centimeters', 'inches', 'pounds', 'grams', 'kilograms',
    'camera', 'vision', 'measure', 'length', 'width', 'height', 'weight', 'dimension', 'object', 'moving', 'track', 'monitor',
    'battery', 'settings', 'bluetooth', 'display', 'volume', 'brightness', 'storage', 'location',
    'whatsapp', 'message', 'youtube', 'spotify', 'chrome', 'browser', 'maps', 'navigate', 'directions', 'gmail', 'calculator',
    'python', 'javascript', 'typescript', 'kotlin', 'java', 'html', 'css', 'debug', 'script', 'function', 'program',
    'coimbatore', 'chennai', 'bengaluru', 'bangalore', 'mumbai', 'delhi', 'hyderabad', 'kolkata', 'kochi', 'madurai',
    'london', 'tokyo', 'paris', 'dubai', 'singapore', 'tomorrow', 'yesterday', 'morning', 'evening', 'afternoon',
    'please', 'hello', 'thanks', 'jarvis', 'quantum', 'physics', 'science', 'history', 'astronomy', 'intelligence', 'artificial',
    'health', 'fitness', 'workout', 'recipe', 'music', 'video', 'picture', 'email', 'letter', 'report', 'document', 'question'
  ];

  // Words that should NOT be aggressively fuzzy-rewritten (prevent mangling normal English / names)
  const PROTECTED = new Set([
    'a', 'an', 'the', 'is', 'am', 'are', 'was', 'were', 'be', 'been', 'to', 'of', 'in', 'on', 'at', 'by', 'for', 'with',
    'from', 'as', 'it', 'its', 'my', 'your', 'our', 'their', 'his', 'her', 'me', 'us', 'him', 'them', 'we', 'they',
    'i', 'you', 'he', 'she', 'no', 'yes', 'ok', 'okay', 'do', 'does', 'did', 'can', 'will', 'would', 'should', 'could',
    'have', 'has', 'had', 'not', 'but', 'and', 'or', 'if', 'so', 'up', 'out', 'all', 'any', 'new', 'old', 'big', 'hot',
    'cold', 'now', 'day', 'sun', 'rain', 'car', 'cat', 'dog', 'man', 'boy', 'girl', 'food', 'time', 'date', 'name', 'city',
    'news', 'tv', 'ai', 'vr', 'ar', 'pdf', 'fx', 'bmi', 'km', 'cm', 'mm', 'mi', 'ft', 'kg', 'lb', 'oz', 'usd', 'inr', 'eur', 'gbp',
    'sir', 'madam', 'boss', 'bro', 'hi', 'hey', 'bye', 'go', 'run', 'set', 'get', 'put', 'add', 'let', 'see', 'say', 'tell', 'ask',
    'play', 'stop', 'call', 'dial', 'sms', 'text', 'mail', 'open', 'find', 'show', 'list', 'read', 'give', 'make', 'take', 'want', 'need',
    'like', 'love', 'good', 'bad', 'best', 'fast', 'slow', 'real', 'live', 'web', 'app', 'url', 'link', 'code', 'api', 'plan', 'task', 'note',
    'india', 'usa', 'uk', 'china', 'japan', 'tamil', 'hindi', 'telugu', 'malayalam', 'french', 'german', 'spanish', 'arabic', 'english',
    'aadhil', 'wait', 'weigh', 'heavy', 'tall', 'long', 'wide', 'size', 'back', 'next', 'prev', 'mute', 'loud', 'dark', 'mode', 'home'
  ]);

  function damerauLevenshtein(a, b) {
    const m = a.length, n = b.length;
    if (m === 0) return n;
    if (n === 0) return m;
    const dp = Array.from({ length: m + 1 }, () => new Array(n + 1).fill(0));
    for (let i = 0; i <= m; i++) dp[i][0] = i;
    for (let j = 0; j <= n; j++) dp[0][j] = j;
    for (let i = 1; i <= m; i++) {
      for (let j = 1; j <= n; j++) {
        const cost = a[i - 1] === b[j - 1] ? 0 : 1;
        dp[i][j] = Math.min(
          dp[i - 1][j] + 1,
          dp[i][j - 1] + 1,
          dp[i - 1][j - 1] + cost
        );
        if (i > 1 && j > 1 && a[i - 1] === b[j - 2] && a[i - 2] === b[j - 1]) {
          dp[i][j] = Math.min(dp[i][j], dp[i - 2][j - 2] + 1);
        }
      }
    }
    return dp[m][n];
  }

  function findFuzzyWord(word) {
    const w = word.toLowerCase();
    if (w.length < 4 || PROTECTED.has(w) || DOMAIN_VOCAB.includes(w)) return null;
    const maxDist = w.length >= 6 ? 2 : 1;
    let best = null;
    let bestDist = maxDist + 1;
    for (let i = 0; i < DOMAIN_VOCAB.length; i++) {
      const cand = DOMAIN_VOCAB[i];
      if (Math.abs(cand.length - w.length) > maxDist) continue;
      if (cand[0] !== w[0] && cand[1] !== w[1]) continue;
      const d = damerauLevenshtein(w, cand);
      if (d > 0 && d < bestDist) {
        bestDist = d;
        best = cand;
      }
    }
    return best;
  }

  function isSkippedToken(tok) {
    if (!tok) return true;
    if (/^https?:\/\//i.test(tok)) return true;
    if (/^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$/.test(tok)) return true;
    if (/\d/.test(tok)) return true;
    if (/^[A-Z]{2,}$/.test(tok) && tok.length <= 5) return true; // acronyms like API, USB, PDF
    return false;
  }

  function preserveCase(orig, fixed) {
    if (!orig) return fixed;
    if (orig[0] === orig[0].toUpperCase() && orig.slice(1) === orig.slice(1).toLowerCase()) {
      return fixed[0].toUpperCase() + fixed.slice(1);
    }
    return fixed;
  }

  function correctSpellingAndPhonetics(raw) {
    const input = String(raw || '').trim();
    if (!input) return { corrected: '', corrections: [] };
    // Never touch fenced code blocks
    if (input.includes('```')) return { corrected: input, corrections: [] };

    const corrections = [];
    const tokens = input.split(/(\s+)/);
    const prevLower = () => {
      for (let k = out.length - 1; k >= 0; k--) {
        const t = out[k].trim();
        if (t) return t.toLowerCase().replace(/[^a-z]/g, '');
      }
      return '';
    };
    const out = [];

    for (let i = 0; i < tokens.length; i++) {
      const part = tokens[i];
      if (/^\s+$/.test(part)) { out.push(part); continue; }

      const m = part.match(/^([("'\[{]*)([A-Za-z0-9._%+-:@/?#=&-]+?)([)"'\]}.,!?;:]*)$/);
      if (!m) { out.push(part); continue; }
      const [, lead, core, trail] = m;
      if (isSkippedToken(core)) { out.push(part); continue; }

      const low = core.toLowerCase();
      // Context-aware homophone fix: "wait" -> "weight" near measurement words (raw or corrected)
      if (low === 'wait') {
        const allLow = (out.join(' ') + ' ' + input).toLowerCase();
        if (/(measure|mesure|measur|length|lenth|lenght|width|height|size|heavy|hvy|grams?|kg|pound|object|this|that|estimate|check)/.test(allLow)) {
          corrections.push({ from: core, to: 'weight', reason: 'context' });
          out.push(lead + preserveCase(core, 'weight') + trail);
          continue;
        }
      }

      if (PHONETIC_MAP[low] && PHONETIC_MAP[low] !== low) {
        const fixed = PHONETIC_MAP[low];
        // Avoid rewriting bare word inside quotes
        if (lead === '"' || lead === "'") { out.push(part); continue; }
        corrections.push({ from: core, to: fixed, reason: 'spell/asr' });
        out.push(lead + preserveCase(core, fixed) + trail);
        continue;
      }

      const fuzzy = findFuzzyWord(low);
      if (fuzzy && fuzzy !== low) {
        if (lead === '"' || lead === "'") { out.push(part); continue; }
        // Extra safety: don't replace capitalized proper nouns that might be names unless inside command position
        const isFirst = prevLower() === '';
        const looksProper = core[0] === core[0].toUpperCase() && core.slice(1) === core.slice(1).toLowerCase();
        if (looksProper && !isFirst && low.length < 6) { out.push(part); continue; }
        corrections.push({ from: core, to: fuzzy, reason: 'fuzzy' });
        out.push(lead + preserveCase(core, fuzzy) + trail);
        continue;
      }

      out.push(part);
    }

    const corrected = out.join('').replace(/\s{2,}/g, ' ').trim();
    return { corrected, corrections };
  }

  function scoreHypothesis(text) {
    const l = String(text || '').toLowerCase().trim();
    if (!l) return -100;
    let score = 0;
    const words = l.split(/\s+/).filter(Boolean);
    for (const w of words) {
      const clean = w.replace(/[^a-z]/g, '');
      if (DOMAIN_VOCAB.includes(clean)) score += 3;
      else if (PROTECTED.has(clean)) score += 1;
      else if (PHONETIC_MAP[clean]) score += 1.5;
    }
    if (/\bjarvis\b/.test(l)) score += 6;
    if (/^(what|who|where|when|why|how|set|open|search|measure|translate|convert|calculate|remind|call|show|tell|explain|research|read)\b/.test(l)) score += 4;
    return score;
  }

  function chooseBestHypothesis(alternatives) {
    if (!Array.isArray(alternatives) || alternatives.length === 0) return '';
    if (alternatives.length === 1) return String(alternatives[0] || '').trim();
    let best = String(alternatives[0] || '').trim();
    let bestScore = scoreHypothesis(best) + 0.5; // slight tie-break boost for primary ASR result
    for (let i = 1; i < alternatives.length; i++) {
      const cand = String(alternatives[i] || '').trim();
      const s = scoreHypothesis(cand);
      if (s > bestScore) {
        bestScore = s;
        best = cand;
      }
    }
    return best;
  }

  /**
   * Main Cognitive Analysis & Intent Assumption pipeline.
   */
  function analyzeAndAssume(rawInput, opts) {
    const options = opts || {};
    const smartCorrect = options.smartCorrect !== false;
    const raw = String(rawInput || '').trim();
    if (!raw) {
      return {
        raw: '', corrected: '', rewrittenQuery: '', wasCorrected: false,
        corrections: [], assumedIntent: 'empty', assumedGoal: '', confidence: 0, alternatives: []
      };
    }

    const { corrected, corrections } = smartCorrect
      ? correctSpellingAndPhonetics(raw)
      : { corrected: raw, corrections: [] };

    const l = corrected.toLowerCase();
    let rewrittenQuery = corrected;
    let assumedIntent = 'chat';
    let assumedGoal = 'Answer your request intelligently';
    let confidence = corrections.length ? 86 : 94;
    const alternatives = [];

    // 1. Direct URL reading / summarization
    const urlMatch = corrected.match(/https?:\/\/[^\s)]+/i);
    if (urlMatch && /\b(read|summari[sz]e|open|check|analy[sz]e|explain|what is on|fetch|browse|visit|load)\b/i.test(l)) {
      assumedIntent = 'web_read';
      assumedGoal = `Read & summarize live webpage (${urlMatch[0].replace(/^https?:\/\//i, '').slice(0, 32)})`;
      rewrittenQuery = `readurl ${urlMatch[0]}`;
      confidence = 96;
    } else if (/^https?:\/\/[^\s]+$/i.test(corrected)) {
      assumedIntent = 'web_read';
      assumedGoal = 'Fetch, read & summarize this webpage';
      rewrittenQuery = `readurl ${corrected}`;
      confidence = 92;
    }
    // 2. Natural timer/alarm intent ("wake me up in 10 minutes", "count down 3 min")
    else if (/\b(wake (?:me )?up|remind me|count ?down|alarm|timer)\b.*\b(\d+)\s*(s|sec|second|seconds|m|min|minute|minutes|h|hr|hour|hours)\b/i.test(l)) {
      const m = l.match(/(\d+)\s*(s|sec|second|seconds|m|min|minute|minutes|h|hr|hour|hours)\b/i);
      const qty = m[1];
      const unit = m[2][0] === 'h' ? 'hours' : m[2][0] === 'm' ? 'minutes' : 'seconds';
      assumedIntent = 'timer';
      assumedGoal = `Set a ${qty} ${unit} timer/alert`;
      rewrittenQuery = `set a timer for ${qty} ${unit}`;
      confidence = 95;
    }
    // 3. Weather natural assumptions ("rain in chennai?", "weather coimbatore", "temp in london")
    else if (/\b(weather|temperature|forecast|rain(?:ing)?|sunny|humidity|umbrella)\b/i.test(l)) {
      const cityM = corrected.match(/\b(?:in|for|at|of)\s+([a-zA-Z\s,]{2,28})[?!.]*$/i)
        || corrected.match(/\b(?:weather|temperature|forecast|rain(?:ing)?|humidity)\s+(?:today\s+|tomorrow\s+)?([a-zA-Z]{3,20})[?!.]*$/i);
      const cityRaw = cityM ? cityM[1].trim() : '';
      const badCity = /^(today|tomorrow|now|here|outside|like|report|update|check|please)$/i.test(cityRaw);
      const city = (cityRaw && !badCity) ? cityRaw : 'Coimbatore';
      assumedIntent = 'weather';
      assumedGoal = `Check live weather & forecast for ${city}`;
      rewrittenQuery = `weather in ${city}`;
      confidence = (cityRaw && !badCity) ? 95 : 84;
      if (!cityRaw || badCity) alternatives.push('Weather in Chennai', 'Weather in Bengaluru');
    }
    // 4. Currency slang normalization ("100 dollar in rupee", "50 usd to inr")
    else if (/\b(\d+(?:\.\d+)?)\s*(dollar|dollars|usd|rupee|rupees|inr|euro|euros|eur|pound|pounds|gbp|dirham|aed|yen|jpy)\s+(?:to|in|into)\s+(dollar|dollars|usd|rupee|rupees|inr|euro|euros|eur|pound|pounds|gbp|dirham|aed|yen|jpy)\b/i.test(l)) {
      const mapCur = { dollar: 'USD', dollars: 'USD', usd: 'USD', rupee: 'INR', rupees: 'INR', inr: 'INR', euro: 'EUR', euros: 'EUR', eur: 'EUR', pound: 'GBP', pounds: 'GBP', gbp: 'GBP', dirham: 'AED', aed: 'AED', yen: 'JPY', jpy: 'JPY' };
      const fm = l.match(/(\d+(?:\.\d+)?)\s*([a-z]+)\s+(?:to|in|into)\s+([a-z]+)/i);
      const from = mapCur[fm[2]] || fm[2].toUpperCase();
      const to = mapCur[fm[3]] || fm[3].toUpperCase();
      assumedIntent = 'fx';
      assumedGoal = `Convert ${fm[1]} ${from} → ${to} using live exchange rates`;
      rewrittenQuery = `${fm[1]} ${from} to ${to}`;
      confidence = 97;
    }
    // 5. Vision / camera measurement intent
    else if (/\b(vision|camera|see this|look at|what is this|what is that on|measure|length and weight|how heavy)\b/i.test(l)
      && /\b(camera|vision|lens|measure|length|weight|heavy|holding|front of me)\b/i.test(l)) {
      assumedIntent = 'vision';
      assumedGoal = 'Open JARVIS Vision+ live camera & analyzer';
      rewrittenQuery = /stop|close|shutdown/i.test(l) ? 'stop camera monitoring' : `activate vision ${corrected}`;
      confidence = 91;
    }
    // 6. Explicit live web search
    else if (/^(?:search|google|look up|web search|find on(?: the)? web|browse)\b/i.test(l) || /\b(latest|live score|stock price|today news|breaking|current price|release date|who won|2026|2027)\b/i.test(l)) {
      assumedIntent = 'web_search';
      const topic = corrected.replace(/^(?:search(?: the web)?(?: for)?|google|look up|web search|find on(?: the)? web(?: for)?|browse)\s+/i, '').trim();
      assumedGoal = `Search the live web for "${topic.slice(0, 42)}"`;
      confidence = 93;
      if (topic.length >= 2) rewrittenQuery = `websearch ${topic}`;
    }
    // 7. Code, translate, note, briefing, app launch
    else if (/\b(write|debug|fix|create)\b.*\b(code|python|javascript|java|kotlin|html|css|sql|script|function|bug)\b/i.test(l) || corrected.includes('```')) {
      assumedIntent = 'code';
      assumedGoal = 'Generate or debug code';
      confidence = 95;
    } else if (/\btranslate\b|\bhow do you say\b/i.test(l)) {
      assumedIntent = 'translate';
      assumedGoal = 'Translate text accurately';
      confidence = 94;
    } else if (/^(?:note|remember|remind me|save this)\b/i.test(l)) {
      assumedIntent = 'note';
      assumedGoal = 'Save to persistent memory bank';
      confidence = 95;
    } else if (/\b(briefing|good morning|good evening|good afternoon)\b/i.test(l)) {
      assumedIntent = 'briefing';
      assumedGoal = 'Compile daily news, weather & telemetry briefing';
      confidence = 96;
    } else if (/\b(open|launch)\s+(youtube|spotify|whatsapp|chrome|maps|camera|settings|gmail|calculator|calendar)\b/i.test(l)) {
      const app = l.match(/\b(youtube|spotify|whatsapp|chrome|maps|camera|settings|gmail|calculator|calendar)\b/i)[1];
      assumedIntent = 'app_open';
      assumedGoal = `Launch ${app[0].toUpperCase() + app.slice(1)} on Android`;
      confidence = 94;
    }
    // 8. Short/incomplete fragments ("tesla news", "blck hol")
    else if (/^[a-zA-Z\s]{3,28}$/.test(corrected) && corrections.length > 0) {
      assumedIntent = 'chat';
      assumedGoal = `Interpret corrected query "${corrected}" & search if needed`;
      confidence = 78;
      alternatives.push(`Search web for ${corrected}`, `Explain ${corrected} in detail`);
    }

    const wasCorrected = corrections.length > 0 || rewrittenQuery.toLowerCase() !== raw.toLowerCase();
    return {
      raw,
      corrected,
      rewrittenQuery,
      wasCorrected,
      corrections,
      assumedIntent,
      assumedGoal,
      confidence: Math.max(40, Math.min(99, confidence)),
      alternatives
    };
  }

  return {
    PHONETIC_MAP,
    DOMAIN_VOCAB,
    damerauLevenshtein,
    correctSpellingAndPhonetics,
    chooseBestHypothesis,
    analyzeAndAssume
  };
});

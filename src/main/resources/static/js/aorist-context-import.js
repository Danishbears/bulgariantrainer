import { $, api, element, load, save, status } from './aorist-common.js';

const base = '/api/aorist-context/imports';
const storageKey = 'bulgariantrainer.aorist.context-import';
const classifications = {
  NEW: 'Новое', UNCHANGED: 'Без изменений', CONFLICT: 'Конфликт', INVALID: 'Ошибка',
};
const fields = {
  format: 'Укажите формат bulgariantrainer.aorist-context.',
  formatVersion: 'Поддерживается только целая версия формата 1.',
  datasetId: 'Проверьте код набора упражнений.',
  datasetRevision: 'Ревизия набора упражнений должна быть положительным целым числом.',
  verbDatasetId: 'Проверьте код требуемого набора глаголов.',
  verbDatasetRevision: 'Ревизия набора глаголов должна быть положительным целым числом.',
  language: 'Язык предложений должен быть bg.',
  translationLanguage: 'Язык перевода должен быть ru.',
  entries: 'Укажите непустой список упражнений.',
  id: 'Укажите идентификатор упражнения длиной до 100 знаков без пробелов по краям.',
  verbId: 'Укажите идентификатор глагола.',
  person: 'Укажите одно из шести поддерживаемых лиц.',
  templateBg: 'В предложении должен быть ровно один пропуск «___».',
  translationRu: 'Укажите непустой русский перевод.',
  feedbackRu: 'Укажите непустое пояснение или уберите это поле.',
};

function describe(issue, preview) {
  const field = issue.path.split('.').at(-1);
  switch (issue.code) {
    case 'DUPLICATE_CONTEXT_ID': return 'Этот идентификатор повторяется в файле.';
    case 'CONTEXT_ID_CONFLICT': return 'В этом наборе уже есть упражнение с таким идентификатором и другим содержанием.';
    case 'CONTEXT_VERB_DATASET_CONFLICT': return 'Этот набор упражнений уже связан с другим набором глаголов или его ревизией.';
    case 'AORIST_CONTEXT_REFLEXIVE_VERB': return 'Для упражнения требуется невозвратный глагол.';
    case 'AORIST_CONTEXT_VERBS_UNAVAILABLE': {
      const reference = `набор глаголов ${preview.verbDatasetId}, ревизия ${preview.verbDatasetRevision}`;
      return issue.path.startsWith('$.entries[')
        ? `Проверьте глагол и формы указанного лица. Требуется ${reference}.`
        : `Требуется ${reference}. Загрузите его в разделе импорта глаголов и проверьте ревизию.`;
    }
    default: return fields[field] || (issue.path === '$'
      ? 'Проверьте синтаксис файла JSON и кодировку UTF-8.'
      : 'Проверьте структуру записи и допустимые поля.');
  }
}

export function mountContextImport(changed) {
  let preview = null;
  let busy = false;
  let pending = load(storageKey)?.importId || null;
  const remember = () => save(storageKey, pending ? { importId: pending } : null);

  function controls() {
    $('ac-upload-fields').disabled = busy || !!pending;
    $('ac-confirm').disabled = busy || !!pending || !preview?.importId;
    $('ac-retry').disabled = busy;
    $('ac-retry').hidden = !pending;
    $('ac-preview').setAttribute('aria-busy', String(busy));
  }

  function showPreview(data) {
    preview = data;
    $('ac-preview').hidden = false;
    $('ac-metadata').textContent = data.datasetId
      ? `Набор упражнений: ${data.datasetId}, ревизия ${data.datasetRevision}. Набор глаголов: ${data.verbDatasetId}, ревизия ${data.verbDatasetRevision}.`
      : '';
    $('ac-counts').textContent = `Новых: ${data.newExercises}. Без изменений: ${data.unchanged}. Конфликтов: ${data.conflicts}. С ошибками: ${data.invalid}.`;
    const errors = [];
    if (data.issue) errors.push(element('li', describe(data.issue, data)));
    for (const row of data.rows) {
      if (row.issue) errors.push(element('li', `${row.id || `Упражнение № ${row.index}`}: ${describe(row.issue, data)}`));
    }
    $('ac-errors').replaceChildren(...errors);
    $('ac-errors').hidden = !errors.length;
    $('ac-rows').replaceChildren(...data.rows.map(row => {
      const item = element('li', `${row.id || `Упражнение № ${row.index}`} · ${classifications[row.classification]}`);
      if (row.templateBg) {
        const sentence = element('p', row.templateBg);
        sentence.lang = 'bg';
        item.append(sentence);
      }
      return item;
    }));
    $('ac-details').open = false;
    $('ac-details').hidden = !data.rows.length;
    status('ac-message', data.importId
      ? 'Предпросмотр готов. Подтвердите импорт, чтобы сохранить результат.'
      : 'Импорт заблокирован. Исправьте указанные ошибки и создайте новый предпросмотр.', !data.importId);
  }

  async function confirm() {
    if (busy || (!pending && !preview?.importId)) return;
    pending ||= preview.importId;
    remember();
    busy = true;
    controls();
    status('ac-message', 'Сохраняем упражнения…');
    try {
      const result = await api(`${base}/confirm`, { method: 'POST', body: { importId: pending } });
      pending = null;
      remember();
      preview = null;
      $('ac-preview').hidden = true;
      $('ac-result').hidden = false;
      $('ac-summary').textContent = `Добавлено: ${result.added}. Без изменений: ${result.unchanged}. Всего в наборе: ${result.total}.`;
      status('ac-message', 'Импорт завершён. Упражнения доступны в новых занятиях.');
      changed();
    } catch (error) {
      if (error.definite) {
        pending = null;
        remember();
        preview = null;
        $('ac-preview').hidden = true;
      }
      status('ac-message', error.definite ? error.message
        : 'Связь прервалась. Повторите подтверждение, чтобы получить сохранённый результат.', true);
    } finally {
      busy = false;
      controls();
      $('ac-message').focus();
    }
  }

  $('ac-file').addEventListener('change', () => {
    preview = null;
    $('ac-preview').hidden = true;
    $('ac-result').hidden = true;
    controls();
  });
  $('ac-upload').addEventListener('submit', async event => {
    event.preventDefault();
    if (busy || pending) return;
    const file = $('ac-file').files[0];
    if (!file) return;
    preview = null;
    $('ac-preview').hidden = true;
    $('ac-result').hidden = true;
    busy = true;
    controls();
    status('ac-message', 'Проверяем упражнения…');
    try {
      const form = new FormData();
      form.append('file', file);
      showPreview(await api(`${base}/preview`, { method: 'POST', form }));
    } catch (error) {
      status('ac-message', error.message, true);
    } finally {
      busy = false;
      controls();
      $('ac-message').focus();
    }
  });
  $('ac-confirm').addEventListener('click', confirm);
  $('ac-retry').addEventListener('click', confirm);
  if (pending) status('ac-message', 'Повторите подтверждение, чтобы узнать результат предыдущего запроса.', true);
  controls();
  return { pending: () => !!pending };
}

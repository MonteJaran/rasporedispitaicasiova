function toggleForm(formId) {
    console.log('Toggling form:', formId);
    const targetForm = document.getElementById(formId);
    if (!targetForm) {
        console.error('Form not found:', formId);
        return;
    }

    const isAlreadyOpen = targetForm.style.display === 'block';

    document.querySelectorAll('.form-container').forEach(f => {
        f.style.display = 'none';
    });

    if (!isAlreadyOpen) {
        targetForm.style.display = 'block';
    }
}

function confirmDelete(formId, entityName) {
    console.log('Confirming deletion of', entityName, 'with form ID:', formId);
    if (confirm(`Da li ste sigurni da želite deaktivirati ovaj ${entityName}?`)) {
        const form = document.getElementById(formId);
        if (form) {
            console.log('Submitting form:', formId);
            if (!form.action) {
                form.action = window.location.href;
            }
            form.submit();
        } else {
            console.error('Form not found:', formId);
            alert('Greška: Forma nije pronađena!');
        }
    }
    return false;
}

function confirmDeleteEvent(formId) {
    console.log('Confirming event deletion with form ID:', formId);
    if (confirm("Da li ste sigurni da želite obrisati ovaj događaj?")) {
        const form = document.getElementById(formId);
        if (form) {
            console.log('Submitting event delete form:', formId);
            if (!form.action) {
                form.action = window.location.href;
            }
            form.submit();
        } else {
            console.error('Form not found:', formId);
            alert('Greška: Forma nije pronađena!');
        }
    }
    return false;
}

function submitDeleteForm(id, action, entityType) {
    console.log('Manual submission for', entityType, 'ID:', id);

    const form = document.createElement('form');
    form.method = 'post';
    form.action = window.location.href;

    const actionField = document.createElement('input');
    actionField.type = 'hidden';
    actionField.name = 'action';
    actionField.value = action;
    form.appendChild(actionField);

    const idField = document.createElement('input');
    idField.type = 'hidden';
    idField.name = 'id';
    idField.value = id;
    form.appendChild(idField);

    document.body.appendChild(form);
    form.submit();
    document.body.removeChild(form);
}

function toDatetimeLocal(raw) {
    if (!raw) return '';
    try {
        if (/^\d+$/.test(String(raw).trim())) {
            let n = Number(raw);
            if (n < 1e12) n = n * 1000;
            const d = new Date(n);
            if (!isNaN(d.getTime())) {
                const yyyy = d.getFullYear();
                const mm = String(d.getMonth() + 1).padStart(2, '0');
                const dd = String(d.getDate()).padStart(2, '0');
                const hh = String(d.getHours()).padStart(2, '0');
                const min = String(d.getMinutes()).padStart(2, '0');
                return `${yyyy}-${mm}-${dd}T${hh}:${min}`;
            }
        }

        let s = String(raw).trim().replace(/^\s+|\s+$/g, '');
        s = s.replace(' ', 'T');

        const m = s.match(/^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})(?::(\d{2}))?/);
        if (m) {
            return `${m[1]}-${m[2]}-${m[3]}T${m[4]}:${m[5]}`;
        }

        const d = new Date(s);
        if (!isNaN(d.getTime())) {
            const yyyy = d.getFullYear();
            const mm = String(d.getMonth() + 1).padStart(2, '0');
            const dd = String(d.getDate()).padStart(2, '0');
            const hh = String(d.getHours()).padStart(2, '0');
            const min = String(d.getMinutes()).padStart(2, '0');
            return `${yyyy}-${mm}-${dd}T${hh}:${min}`;
        }
    } catch (e) {
    }
    return '';
}

(function initAdminThemeSwitch() {
    const STORAGE_KEY = 'admin_theme';
    const root = document.documentElement;

    function getSavedTheme() {
        try {
            return localStorage.getItem(STORAGE_KEY) || 'light';
        } catch (e) {
            return 'light';
        }
    }

    function saveTheme(mode) {
        try {
            localStorage.setItem(STORAGE_KEY, mode);
        } catch (e) {
        }
    }

    function syncButton() {
        const btn = document.getElementById('themeToggle');
        if (!btn) return;
        const isDark = root.getAttribute('data-theme') === 'dark';
        btn.setAttribute('aria-pressed', String(isDark));
        btn.textContent = isDark ? 'Light mode' : 'Dark mode';
    }

    function applyTheme(theme) {
        const mode = theme === 'dark' ? 'dark' : 'light';
        root.setAttribute('data-theme', mode);
        saveTheme(mode);
        syncButton();
    }

    // Primijeni odmah da se smanji bljesak pri učitavanju
    applyTheme(getSavedTheme());

    document.addEventListener('DOMContentLoaded', function () {
        syncButton();
        const btn = document.getElementById('themeToggle');
        if (btn) {
            btn.addEventListener('click', function () {
                const current = root.getAttribute('data-theme') === 'dark' ? 'dark' : 'light';
                applyTheme(current === 'dark' ? 'light' : 'dark');
            });
        }
    });
})();

document.addEventListener('DOMContentLoaded', function() {
    console.log('Admin JS loaded');

    const deleteForms = document.querySelectorAll('form[id^="delete-"]');
    console.debug('Found', deleteForms.length, 'delete forms');

    deleteForms.forEach(form => {
        let fid = form.id || '';
        try {
            if (!fid) {
                const idInput = form.querySelector('input[name="id"]');
                if (idInput && idInput.value) fid = idInput.value;
            }
        } catch (e) {
        }
        console.debug('Found delete form id:', fid || '[no id]');

        if (!form.action) {
            form.action = window.location.href;
        }
    });

    const isOnlineCheckbox = document.getElementById('is_online');
    if (isOnlineCheckbox) {
        console.log('Found online event checkbox');
        isOnlineCheckbox.addEventListener('change', function() {
            const roomSelection = document.getElementById('room_selection');
            if (roomSelection) {
                roomSelection.style.display = this.checked ? 'none' : 'block';
            }
        });
    }

    if (!document.getElementById('admin-edit-modal')) {
        const modal = document.createElement('div');
        modal.id = 'admin-edit-modal';
        modal.style.display = 'none';
        modal.innerHTML = '<div class="aem-overlay" style="position:fixed;inset:0;background:rgba(0,0,0,0.5);display:flex;align-items:center;justify-content:center;z-index:9999;">' +
            '<div class="aem-dialog" style="background:#0b1220;padding:20px;border-radius:8px;max-width:600px;width:90%;color:#fff;">' +
            '<button id="aem-close" style="float:right;background:transparent;border:none;color:#fff;font-size:18px;cursor:pointer;">&times;</button>' +
            '<div id="aem-content"></div>' +
            '</div></div>';
        document.body.appendChild(modal);

        modal.querySelector('#aem-close').addEventListener('click', () => {
            modal.style.display = 'none';
        });
        modal.querySelector('.aem-overlay').addEventListener('click', (ev) => {
            if (ev.target.classList.contains('aem-overlay')) modal.style.display = 'none';
        });
    }

    document.body.addEventListener('click', function(e) {
        const btn = e.target.closest('.edit-button[data-entity]');
        if (!btn) return;
        e.preventDefault();

        const entity = btn.dataset.entity;
        const attrs = {};
        for (let i = 0; i < btn.attributes.length; i++) {
            const at = btn.attributes[i];
            if (at.name.startsWith('data-')) {
                const key = at.name.slice(5);
                attrs[key] = at.value;
            }
        }

        openEditModal(entity, attrs);
    });
});

function openEditModal(entity, data) {
    const modal = document.getElementById('admin-edit-modal');
    const content = modal.querySelector('#aem-content');
    const map = {
        'profesor': { action: 'update_profesor', idField: 'profesor_id', title: 'Uredi profesora' },
        'predmet': { action: 'update_predmet', idField: 'course_id', title: 'Uredi predmet' },
        'sala': { action: 'update_sala', idField: 'sala_id', title: 'Uredi salu' },
        'dogadjaj': { action: 'update_dogadjaj', idField: 'dogadjaj_id', title: 'Uredi događaj' }
    };

    if (data.payload) {
        try {
            const parsed = JSON.parse(data.payload);
            for (const k in parsed) {
                if (!(k in data)) data[k] = parsed[k];
                else data[k] = parsed[k];
            }
        } catch (e) {
            console.warn('Failed to parse data-payload JSON', e);
        }
    }

    map['account'] = { action: 'update_account', idField: 'account_id', title: 'Uredi nalog' };
    map['academic_year'] = { action: 'update_academic_year', idField: 'year_id', title: 'Uredi akademsku godinu' };

    if (!map[entity]) {
        alert('Editing for "' + entity + '" is not implemented in this editor.');
        return;
    }

    const cfg = map[entity];

    const form = document.createElement('form');
    form.method = 'post';
    form.action = window.location.href;

    const actionInput = document.createElement('input');
    actionInput.type = 'hidden';
    actionInput.name = 'action';
    actionInput.value = cfg.action;
    form.appendChild(actionInput);

    const idInput = document.createElement('input');
    idInput.type = 'hidden';
    idInput.name = cfg.idField;
    let idVal = '';
    if (data.id) idVal = data.id;
    else if (data[cfg.idField]) idVal = data[cfg.idField];
    else {
        const camel = cfg.idField.replace(/_([a-z])/g, (m,p)=>p.toUpperCase());
        if (data[camel]) idVal = data[camel];
        else if (data.course_id) idVal = data.course_id;
        else if (data.courseId) idVal = data.courseId;
    }
    idInput.value = idVal || '';
    form.appendChild(idInput);

    const h = document.createElement('h3');
    h.textContent = cfg.title;
    form.appendChild(h);

    if (entity === 'profesor') {
        const lblName = document.createElement('label'); lblName.textContent = 'Ime i prezime:';
        const inpName = document.createElement('input'); inpName.type = 'text'; inpName.name = 'full_name'; inpName.required = true; inpName.value = data.full_name || '';
        form.appendChild(lblName); form.appendChild(inpName);

        const lblEmail = document.createElement('label'); lblEmail.textContent = 'Email:';
        const inpEmail = document.createElement('input'); inpEmail.type = 'email'; inpEmail.name = 'email'; inpEmail.required = true; inpEmail.value = data.email || '';
        form.appendChild(lblEmail); form.appendChild(inpEmail);

        const hr = document.createElement('hr'); hr.style.margin = '14px 0'; hr.style.borderColor = '#444';
        form.appendChild(hr);

        const lblUser = document.createElement('label'); lblUser.textContent = 'Korisničko ime (ostavite prazno ako nema nalog):';
        const inpUser = document.createElement('input'); inpUser.type = 'text'; inpUser.name = 'username'; inpUser.value = data.username || '';
        form.appendChild(lblUser); form.appendChild(inpUser);

        const lblPass = document.createElement('label');
        lblPass.textContent = data.has_account === '1'
            ? 'Nova lozinka (ostavite prazno ako ne mijenjate):'
            : 'Lozinka (obavezno ako kreirate novi nalog):';
        const inpPass = document.createElement('input'); inpPass.type = 'password'; inpPass.name = 'password';
        form.appendChild(lblPass); form.appendChild(inpPass);

        const lblRole = document.createElement('label'); lblRole.textContent = 'Uloga:';
        const selRole = document.createElement('select'); selRole.name = 'role';
        ['PROFESSOR', 'ADMIN'].forEach(r => {
            const o = document.createElement('option');
            o.value = r;
            o.textContent = r;
            if ((data.role || 'PROFESSOR') === r) o.selected = true;
            selRole.appendChild(o);
        });
        form.appendChild(lblRole); form.appendChild(selRole);
    }

    if (entity === 'academic_year') {
        const lblLabel = document.createElement('label'); lblLabel.textContent = 'Naziv godine (202X/202Y):';
        const inpLabel = document.createElement('input'); inpLabel.type = 'text'; inpLabel.name = 'year_label'; inpLabel.required = true; inpLabel.value = data.year_label || '';
        form.appendChild(lblLabel); form.appendChild(inpLabel);

        const lblWinter = document.createElement('label'); lblWinter.textContent = 'Početak zimskog semestra:';
        const inpWinter = document.createElement('input'); inpWinter.type = 'date'; inpWinter.name = 'winter_semester_start'; inpWinter.required = true; inpWinter.value = data.winter_semester_start || '';
        form.appendChild(lblWinter); form.appendChild(inpWinter);

        const lblSummer = document.createElement('label'); lblSummer.textContent = 'Početak ljetnjeg semestra:';
        const inpSummer = document.createElement('input'); inpSummer.type = 'date'; inpSummer.name = 'summer_semester_start'; inpSummer.required = true; inpSummer.value = data.summer_semester_start || '';
        form.appendChild(lblSummer); form.appendChild(inpSummer);

        const cbRow = document.createElement('div'); cbRow.className = 'checkbox-row';
        const inpActive = document.createElement('input'); inpActive.type = 'checkbox'; inpActive.name = 'is_active';
        inpActive.checked = (data.is_active === 'true' || data.is_active === true || data.is_active === '1');
        const txt = document.createTextNode(' Aktivna');
        cbRow.appendChild(inpActive); cbRow.appendChild(txt);
        form.appendChild(cbRow);
    }

    if (entity === 'predmet') {
        const lblName = document.createElement('label'); lblName.textContent = 'Naziv predmeta:';
        const inpName = document.createElement('input'); inpName.type = 'text'; inpName.name = 'name'; inpName.required = true; inpName.value = data.name || '';
        form.appendChild(lblName); form.appendChild(inpName);

        const lblCode = document.createElement('label'); lblCode.textContent = 'Šifra predmeta:';
        const inpCode = document.createElement('input'); inpCode.type = 'text'; inpCode.name = 'code'; inpCode.required = true; inpCode.value = data.code || '';
        form.appendChild(lblCode); form.appendChild(inpCode);

        const lblSemester = document.createElement('label'); lblSemester.textContent = 'Semestar:';
        const inpSem = document.createElement('input'); inpSem.type = 'number'; inpSem.name = 'semester'; inpSem.min = 1; inpSem.max = 12; inpSem.required = true; inpSem.value = data.semester || '';
        form.appendChild(lblSemester); form.appendChild(inpSem);

        const lblLectures = document.createElement('label'); lblLectures.textContent = 'Fond časova - predavanja (sedmično):';
        const inpLectures = document.createElement('input'); inpLectures.type = 'number'; inpLectures.name = 'lectures_per_week'; inpLectures.min = 0; inpLectures.step = 1; inpLectures.required = true; inpLectures.value = data.lectures_per_week || 0;
        form.appendChild(lblLectures); form.appendChild(inpLectures);

        const lblExercises = document.createElement('label'); lblExercises.textContent = 'Fond časova - vježbe (sedmično):';
        const inpExercises = document.createElement('input'); inpExercises.type = 'number'; inpExercises.name = 'exercises_per_week'; inpExercises.min = 0; inpExercises.step = 1; inpExercises.required = true; inpExercises.value = data.exercises_per_week || 0;
        form.appendChild(lblExercises); form.appendChild(inpExercises);

        const lblLabs = document.createElement('label'); lblLabs.textContent = 'Fond časova - lab (sedmično):';
        const inpLabs = document.createElement('input'); inpLabs.type = 'number'; inpLabs.name = 'labs_per_week'; inpLabs.min = 0; inpLabs.step = 1; inpLabs.required = true; inpLabs.value = data.labs_per_week || 0;
        form.appendChild(lblLabs); form.appendChild(inpLabs);

        const lblStudents = document.createElement('label'); lblStudents.textContent = 'Očekivan broj studenata (za poređenje sa kapacitetom sale, opciono):';
        const inpStudents = document.createElement('input'); inpStudents.type = 'number'; inpStudents.name = 'expected_students'; inpStudents.min = 0; inpStudents.step = 1; inpStudents.placeholder = 'npr. 35'; inpStudents.value = data.expected_students || '';
        form.appendChild(lblStudents); form.appendChild(inpStudents);

        const lblParallel = document.createElement('label'); lblParallel.textContent = 'Broj paralelnih grupa istovremeno (1 = jedna grupa):';
        const inpParallel = document.createElement('input'); inpParallel.type = 'number'; inpParallel.name = 'parallel_groups'; inpParallel.min = 1; inpParallel.step = 1; inpParallel.value = data.parallel_groups || 1;
        form.appendChild(lblParallel); form.appendChild(inpParallel);

        const cbRow = document.createElement('div'); cbRow.className = 'checkbox-row';
        const inpOptional = document.createElement('input'); inpOptional.type = 'checkbox'; inpOptional.name = 'is_optional'; inpOptional.checked = (data.is_optional === '1' || data.is_optional === 'true' || data.is_optional === 'on');
        const txt = document.createTextNode(' Izborni predmet');
        cbRow.appendChild(inpOptional); cbRow.appendChild(txt);
        form.appendChild(cbRow);

        const cbRowOnline = document.createElement('div'); cbRowOnline.className = 'checkbox-row';
        const inpOnline = document.createElement('input'); inpOnline.type = 'checkbox'; inpOnline.name = 'is_online'; inpOnline.checked = (data.is_online === '1' || data.is_online === 'true' || data.is_online === 'on');
        const txtOnline = document.createTextNode(' Ne zahtijeva salu (onlajn nastava)');
        cbRowOnline.appendChild(inpOnline); cbRowOnline.appendChild(txtOnline);
        form.appendChild(cbRowOnline);

        const cbRowLab = document.createElement('div'); cbRowLab.className = 'checkbox-row';
        const inpReqLab = document.createElement('input'); inpReqLab.type = 'checkbox'; inpReqLab.name = 'requires_computer_lab'; inpReqLab.checked = (data.requires_computer_lab === '1' || data.requires_computer_lab === 'true' || data.requires_computer_lab === 'on');
        const txtReqLab = document.createTextNode(' Zahtijeva računarsku salu');
        cbRowLab.appendChild(inpReqLab); cbRowLab.appendChild(txtReqLab);
        form.appendChild(cbRowLab);

        const profSection = document.createElement('div');
        profSection.style.marginTop = '15px';
        profSection.style.borderTop = '1px solid #444';
        profSection.style.paddingTop = '10px';

        const hProf = document.createElement('h4'); hProf.textContent = 'Predavači'; hProf.style.marginBottom = '10px';
        profSection.appendChild(hProf);

        const paInput = document.createElement('input');
        paInput.type = 'hidden';
        paInput.name = 'prof_assignments';
        form.appendChild(paInput);

        let currentAssignments = [];
        try {
            if (typeof data.professors === 'string') {
                currentAssignments = JSON.parse(data.professors);
            } else if (Array.isArray(data.professors)) {
                currentAssignments = data.professors;
            } else if (data.professors_list) {
                currentAssignments = JSON.parse(data.professors_list);
            }
        } catch(e) { console.error('Error parsing professors', e); }

        const listContainer = document.createElement('div');
        listContainer.className = 'prof-list';
        listContainer.style.marginBottom = '10px';
        profSection.appendChild(listContainer);

        const roleLabels = {
            'BOTH': 'Predavanja, vježbe i ispit',
            'LECTURE': 'Predavanja i ispit',
            'EXERCISE': 'Vježbe / Lab'
        };

        function resolveRole(item) {
            if (item.role && roleLabels[item.role]) return item.role;
            return item.is_assistant ? 'EXERCISE' : 'BOTH';
        }

        function updateHiddenInput() {
            const payload = currentAssignments.map(a => {
                const role = resolveRole(a);
                return {
                    professor_id: a.id || a.professor_id,
                    role: role,
                    is_assistant: role === 'EXERCISE' ? 1 : 0
                };
            });
            paInput.value = JSON.stringify(payload);
        }

        function renderList() {
            listContainer.innerHTML = '';
            currentAssignments.forEach((p, idx) => {
                const row = document.createElement('div');
                row.style.display = 'flex';
                row.style.justifyContent = 'space-between';
                row.style.alignItems = 'center';
                row.style.gap = '8px';
                row.style.background = 'rgba(255,255,255,0.05)';
                row.style.padding = '6px 10px';
                row.style.marginBottom = '6px';
                row.style.borderRadius = '4px';

                let name = p.name || p.full_name;
                if (!name && window.adminData && window.adminData.professors) {
                    const found = window.adminData.professors.find(x => x.id == (p.id || p.professor_id));
                    if (found) name = found.full_name;
                }
                name = name || 'Prof ID: ' + (p.id || p.professor_id);

                const span = document.createElement('span');
                span.textContent = name;
                span.style.flex = '1';
                row.appendChild(span);

                const roleSelect = document.createElement('select');
                roleSelect.style.width = 'auto';
                roleSelect.style.margin = '0';
                roleSelect.style.padding = '3px 6px';
                const currentRole = resolveRole(p);
                Object.entries(roleLabels).forEach(([val, label]) => {
                    const opt = document.createElement('option');
                    opt.value = val;
                    opt.textContent = label;
                    if (val === currentRole) opt.selected = true;
                    roleSelect.appendChild(opt);
                });
                roleSelect.onchange = () => {
                    currentAssignments[idx].role = roleSelect.value;
                    currentAssignments[idx].is_assistant = roleSelect.value === 'EXERCISE' ? 1 : 0;
                    updateHiddenInput();
                };
                row.appendChild(roleSelect);

                const btnRem = document.createElement('button');
                btnRem.textContent = '×';
                btnRem.title = 'Ukloni sa predmeta';
                btnRem.style.color = '#ff4444';
                btnRem.style.background = 'none';
                btnRem.style.border = 'none';
                btnRem.style.fontSize = '18px';
                btnRem.style.cursor = 'pointer';
                btnRem.onclick = (e) => {
                    e.preventDefault();
                    currentAssignments.splice(idx, 1);
                    renderList();
                    updateHiddenInput();
                };
                row.appendChild(btnRem);
                listContainer.appendChild(row);
            });
            updateHiddenInput();
        }

        form.appendChild(profSection);

        const ruleText = document.createElement('p');
        ruleText.style.fontSize = '12px';
        ruleText.style.color = '#888';
        ruleText.style.marginTop = '5px';
        ruleText.textContent = 'Nove predavače dodajete preko dugmeta "+ Pridruži Profesora".';
        form.appendChild(ruleText);

        renderList();
    }

    if (entity === 'dogadjaj') {
        const lblCourse = document.createElement('label'); lblCourse.textContent = 'Predmet (ID):';
        const inpCourse = document.createElement('input'); inpCourse.type = 'number'; inpCourse.name = 'course_id'; inpCourse.required = true; inpCourse.value = data.course_id || data.courseId || '';
        form.appendChild(lblCourse); form.appendChild(inpCourse);

        const lblProf = document.createElement('label'); lblProf.textContent = 'Profesor (ID):';
        const inpProf = document.createElement('input'); inpProf.type = 'number'; inpProf.name = 'professor_id'; inpProf.required = true; inpProf.value = data.professor_id || data.professorId || '';
        form.appendChild(lblProf); form.appendChild(inpProf);

        const lblType = document.createElement('label'); lblType.textContent = 'Tip događaja:';
        const selType = document.createElement('select'); selType.name = 'type';
        const optExam = document.createElement('option'); optExam.value = 'EXAM'; optExam.textContent = 'Ispit';
        const optCol = document.createElement('option'); optCol.value = 'COLLOQUIUM'; optCol.textContent = 'Kolokvijum';
        selType.appendChild(optExam); selType.appendChild(optCol);
        if ((data.type || data.type_enum) === 'COLLOQUIUM') selType.value = 'COLLOQUIUM'; else selType.value = 'EXAM';
        form.appendChild(lblType); form.appendChild(selType);

        const lblStart = document.createElement('label'); lblStart.textContent = 'Početak:';
        const inpStart = document.createElement('input'); inpStart.type = 'datetime-local'; inpStart.name = 'starts_at'; inpStart.value = toDatetimeLocal(data.starts_at || data.startsAt || '');
        form.appendChild(lblStart); form.appendChild(inpStart);

        const lblEnd = document.createElement('label'); lblEnd.textContent = 'Kraj:';
        const inpEnd = document.createElement('input'); inpEnd.type = 'datetime-local'; inpEnd.name = 'ends_at'; inpEnd.value = toDatetimeLocal(data.ends_at || data.endsAt || '');
        form.appendChild(lblEnd); form.appendChild(inpEnd);

        const cbOnline = document.createElement('div'); cbOnline.className = 'checkbox-row';
        const inpOnline = document.createElement('input'); inpOnline.type = 'checkbox'; inpOnline.name = 'is_online'; inpOnline.checked = (data.is_online === '1' || data.is_online === 'true' || data.is_online === 'on');
        cbOnline.appendChild(inpOnline); cbOnline.appendChild(document.createTextNode(' Online događaj'));
        form.appendChild(cbOnline);

        const lblRoom = document.createElement('label'); lblRoom.textContent = 'Sala (ID):';
        const inpRoom = document.createElement('input'); inpRoom.type = 'number'; inpRoom.name = 'room_id'; inpRoom.value = data.room_id || data.roomId || '';
        form.appendChild(lblRoom); form.appendChild(inpRoom);

        const lblNotes = document.createElement('label'); lblNotes.textContent = 'Napomene:';
        const taNotes = document.createElement('textarea'); taNotes.name = 'notes'; taNotes.rows = 3; taNotes.value = data.notes || '';
        form.appendChild(lblNotes); form.appendChild(taNotes);

        const cbPub = document.createElement('div'); cbPub.className = 'checkbox-row';
        const inpPub = document.createElement('input'); inpPub.type = 'checkbox'; inpPub.name = 'is_published'; inpPub.checked = (data.is_published === '1' || data.is_published === 'true' || data.is_published === 'on');
        cbPub.appendChild(inpPub); cbPub.appendChild(document.createTextNode(' Objavljeno'));
        form.appendChild(cbPub);

        if (data.event_professor_id) {
            const ep = document.createElement('input'); ep.type = 'hidden'; ep.name = 'event_professor_id'; ep.value = data.event_professor_id; form.appendChild(ep);
        }
    }

    if (entity === 'sala') {
        const lblCode = document.createElement('label'); lblCode.textContent = 'Oznaka sale:';
        const inpCode = document.createElement('input'); inpCode.type = 'text'; inpCode.name = 'code'; inpCode.required = true; inpCode.value = data.code || '';
        form.appendChild(lblCode); form.appendChild(inpCode);

        const lblCap = document.createElement('label'); lblCap.textContent = 'Kapacitet:';
        const inpCap = document.createElement('input'); inpCap.type = 'number'; inpCap.name = 'capacity'; inpCap.min = 1; inpCap.required = true; inpCap.value = data.capacity || '';
        form.appendChild(lblCap); form.appendChild(inpCap);

        const cbLab = document.createElement('div'); cbLab.className = 'checkbox-row';
        const inpLab = document.createElement('input'); inpLab.type = 'checkbox'; inpLab.name = 'is_computer_lab'; inpLab.checked = (data.is_computer_lab === '1' || data.is_computer_lab === 'true' || data.is_computer_lab === 'on');
        cbLab.appendChild(inpLab); cbLab.appendChild(document.createTextNode(' Računarska sala'));
        form.appendChild(cbLab);

        const lblFaculty = document.createElement('label'); lblFaculty.textContent = 'Kome sala prioritetno pripada (npr. FIT), prazno = dijeljena/na zahtjev:';
        const inpFaculty = document.createElement('input'); inpFaculty.type = 'text'; inpFaculty.name = 'faculty_code'; inpFaculty.maxLength = 20; inpFaculty.placeholder = 'npr. FIT'; inpFaculty.value = data.faculty_code || '';
        form.appendChild(lblFaculty); form.appendChild(inpFaculty);
    }

    if (entity === 'account') {
        const lblUser = document.createElement('label'); lblUser.textContent = 'Korisničko ime:';
        const inpUser = document.createElement('input'); inpUser.type = 'text'; inpUser.name = 'username'; inpUser.required = true; inpUser.value = data.username || '';
        form.appendChild(lblUser); form.appendChild(inpUser);

        const lblPass = document.createElement('label'); lblPass.textContent = 'Nova lozinka (ostavite prazno ako ne mijenjate):';
        const inpPass = document.createElement('input'); inpPass.type = 'password'; inpPass.name = 'password';
        form.appendChild(lblPass); form.appendChild(inpPass);

        const lblRole = document.createElement('label'); lblRole.textContent = 'Uloga:';
        const selRole = document.createElement('select'); selRole.name = 'role';
        ['ADMIN','PROFESSOR'].forEach(r => { const o = document.createElement('option'); o.value = r; o.textContent = r; if ((data.role || data.role_enum) === r) o.selected = true; selRole.appendChild(o); });
        form.appendChild(lblRole); form.appendChild(selRole);

        const lblProf = document.createElement('label'); lblProf.textContent = 'Povezani profesor (opcionalno):';
        const selProf = document.createElement('select'); selProf.name = 'professor_id';
        const optNone = document.createElement('option'); optNone.value = ''; optNone.textContent = 'Nije povezano sa profesorom'; selProf.appendChild(optNone);
        try {
            const profs = window.adminData && window.adminData.professors ? window.adminData.professors : [];
            profs.forEach(p => {
                const o = document.createElement('option'); o.value = p.id; o.textContent = p.full_name + ' (' + p.email + ')';
                if (String(data.professor_id) === String(p.id)) o.selected = true;
                selProf.appendChild(o);
            });
        } catch (e) {
            console.warn('Could not populate professors select', e);
        }
        form.appendChild(lblProf); form.appendChild(selProf);

        const cbAct = document.createElement('div'); cbAct.className = 'checkbox-row';
        const inpAct = document.createElement('input'); inpAct.type = 'checkbox'; inpAct.name = 'is_active'; inpAct.checked = (data.is_active === '1' || data.is_active === 'true' || data.is_active === 1 || data.is_active === true);
        cbAct.appendChild(inpAct); cbAct.appendChild(document.createTextNode(' Aktivan'));
        form.appendChild(cbAct);
    }

    const submit = document.createElement('button'); submit.type = 'submit'; submit.textContent = 'Sačuvaj izmjene'; submit.className = 'action-button save-button';
    form.appendChild(submit);

    content.innerHTML = '';
    content.appendChild(form);
    modal.style.display = 'block';
}
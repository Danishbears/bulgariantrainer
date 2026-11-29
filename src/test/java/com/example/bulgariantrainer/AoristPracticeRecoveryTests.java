package com.example.bulgariantrainer;

import com.example.bulgariantrainer.dto.AoristDtos;
import com.example.bulgariantrainer.dto.AoristPracticeDtos.*;
import com.example.bulgariantrainer.entity.*;
import com.example.bulgariantrainer.repository.*;
import com.example.bulgariantrainer.service.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.web.MockMultipartFile;
import tools.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class AoristPracticeRecoveryTests {
    @TempDir Path directory;
    @ParameterizedTest @EnumSource(value=AoristExerciseType.class, names={"TYPED","MULTIPLE_CHOICE"})
    void fileDatabaseRestartsRestoreSnapshotsOptionsFeedbackAndExactlyOnceSchedules(AoristExerciseType type) throws Exception {
        String url="jdbc:h2:file:"+directory.resolve(type.name()).toString().replace('\\','/')+";WRITE_DELAY=0";
        var request=new StartRequest(UUID.randomUUID(),2,type,List.of("1sg","1pl"),null,null,StudyScope.NEW,"recovery",false);
        SessionResponse submitted; List<Long> ids; String originalAnswer; long firstQuestion;
        SessionResponse initial;
        try(var context=open(url)) {
            var json=context.getBean(AoristJson.class);
            var document=(ObjectNode)json.tree(Files.readString(Path.of("learning-materials/aorist/bulgarian_aorist_40.json")));
            ObjectNode entry=null;
            for(var node:document.path("entries")) if(node.path("lemma").asText().equals("чета")) entry=(ObjectNode)node.deepCopy();
            assertThat(entry).isNotNull();
            document.remove("entries"); document.put("datasetId","recovery");
            var verbs=context.getBean(AoristVerbService.class);
            var verb=verbs.create(new AoristDtos.Request("recovery",null,entry,document));
            var practice=context.getBean(AoristPracticeService.class);
            initial=practice.start(request);
            var queue=context.getBean(AoristQuestionRepository.class).findBySessionIdOrderByPositionAsc(initial.id());
            ids=queue.stream().map(AoristQuestion::getId).toList(); firstQuestion=initial.currentQuestion().id();
            originalAnswer=verb.entry().forms().get(initial.currentQuestion().prompt().person()).getFirst();
            submitted=submit(practice,initial,originalAnswer);
            assertThat(submitted.currentPosition()).isEqualTo(1); assertThat(submitted.status()).isEqualTo(SessionStatus.IN_PROGRESS);
            assertThat(submitted.currentQuestion().feedback().acceptedAnswers()).containsExactly(originalAnswer);
            entry.put("note","Edited after start: full paradigm must stay private");
            for(String person:AoristValidation.PERSONS) ((ObjectNode)entry.path("forms")).putArray(person).add("променена форма");
            verb=verbs.update(verb.id(),new AoristDtos.Request("recovery",verb.version(),entry,null));
            verbs.archive(verb.id(),new AoristDtos.ArchiveRequest(verb.version(),true));
        }
        SessionResponse revealed;
        try(var context=open(url)) {
            var practice=context.getBean(AoristPracticeService.class);
            assertThat(practice.current(submitted.id())).isEqualTo(submitted); assertThat(practice.start(request)).isEqualTo(submitted);
            assertThat(submit(practice,initial,originalAnswer)).isEqualTo(submitted);
            assertThat(context.getBean(AoristQuestionRepository.class).findBySessionIdOrderByPositionAsc(submitted.id()).stream().map(AoristQuestion::getId).toList()).isEqualTo(ids);
            var second=practice.next(submitted.id(),new QuestionRequest(firstQuestion));
            assertThat(second.currentPosition()).isEqualTo(2); assertThat(second.currentQuestion().feedback()).isNull();
            assertThat(second.currentQuestion().options().stream().map(Option::text)).doesNotContain("променена форма");
            assertThat(practice.current(second.id())).isEqualTo(second);
            revealed=practice.reveal(second.id(),new QuestionRequest(second.currentQuestion().id()));
            assertThat(revealed.status()).isEqualTo(SessionStatus.COMPLETED); assertThat(revealed.correctAnswers()).isEqualTo(1);
            assertThat(revealed.independentRecallCorrect()).isEqualTo(type==AoristExerciseType.TYPED?1:0);
            assertThat(revealed.currentQuestion().feedback().acceptedAnswers()).doesNotContain("променена форма");
        }
        try(var context=open(url)) {
            var practice=context.getBean(AoristPracticeService.class);
            assertThat(practice.current(revealed.id())).isEqualTo(revealed);
            assertThat(practice.reveal(revealed.id(),new QuestionRequest(revealed.currentQuestion().id()))).isEqualTo(revealed);
            var results=practice.results(revealed.id());
            assertThat(results.accuracyPercent()).isEqualTo(100.0); assertThat(results.items().stream().map(ReviewItem::outcome)).containsExactly("CORRECT","REVEALED");
            assertThat(results.mistakes()).isEmpty();
            var rows=context.getBean(AoristProgressRepository.class).findAll(); assertThat(rows).hasSize(2);
            assertThat(rows).allMatch(p->p.getExerciseType()==type && p.getTotalAttempts()==1 && p.getRepetitionInterval()==1);
            assertThat(rows.stream().mapToInt(AoristProgress::getCorrectAttempts).sum()).isEqualTo(1);
            assertThat(context.getBean(AoristAttemptRepository.class).count()).isEqualTo(2);
            assertThat(practice.next(revealed.id(),new QuestionRequest(revealed.currentQuestion().id())).currentQuestion()).isNull();
            assertThat(submit(practice,initial,originalAnswer).currentQuestion()).isNull();
            assertThat(context.getBean(AoristAttemptRepository.class).count()).isEqualTo(2);
        }
        // The supported backup is a copy of the closed H2 file, including all modes' tables.
        Path backup=directory.resolve(type.name()+"-backup.mv.db");
        Files.copy(directory.resolve(type.name()+".mv.db"),backup);
        String restoredUrl="jdbc:h2:file:"+directory.resolve(type.name()+"-backup").toString().replace('\\','/')+";WRITE_DELAY=0";
        try(var context=open(restoredUrl)) {
            var practice=context.getBean(AoristPracticeService.class);
            var restored=practice.current(revealed.id());
            assertThat(restored.settings()).isEqualTo(initial.settings());
            assertThat(restored.currentQuestion()).isNull();
            assertThat(practice.results(revealed.id()).items().stream().map(ReviewItem::outcome)).containsExactly("CORRECT","REVEALED");
            assertThat(context.getBean(AoristAttemptRepository.class).count()).isEqualTo(2);
            assertThat(context.getBean(AoristProgressRepository.class).findAll()).hasSize(2)
                    .allMatch(p->p.getExerciseType()==type && p.getTotalAttempts()==1);
            var stats=context.getBean(AoristStatisticsService.class).overview("recovery");
            var mode=stats.exercises().stream().filter(e->e.exerciseType()==type).findFirst().orElseThrow();
            assertThat(mode.answered()).isEqualTo(1); assertThat(mode.correct()).isEqualTo(1);
            assertThat(mode.revealed()).isEqualTo(1); assertThat(mode.dueForReview()).isZero();
            assertThat(context.getBean(AoristVerbRepository.class).findAll()).hasSize(1).allMatch(AoristVerb::isArchived);
        }
    }
    @Test
    void contextSnapshotSurvivesVerbEditsAndFileDatabaseRestart() throws Exception {
        String url="jdbc:h2:file:"+directory.resolve("context").toString().replace('\\','/')+";WRITE_DELAY=0";
        var request=new StartRequest(UUID.randomUUID(),null,AoristExerciseType.CONTEXT_TYPED,null,null,null,null,null,null);
        SessionResponse first,second;
        List<Long> originalOrder;
        try(var app=open(url)) {
            var imports=app.getBean(AoristImportService.class);
            var preview=imports.preview(new MockMultipartFile("file","core.json","application/json",
                    Files.readAllBytes(Path.of("learning-materials/aorist/bulgarian_aorist_40.json"))));
            imports.confirm(new AoristDtos.ConfirmRequest(preview.importId(),UUID.randomUUID(),
                    preview.entries().stream().map(e->new AoristDtos.Selection(e.externalId(),e.expectedVersion())).toList(),false));

            var practice=app.getBean(AoristPracticeService.class);
            first=practice.start(request);
            originalOrder=app.getBean(AoristQuestionRepository.class).findBySessionIdOrderByPositionAsc(first.id()).stream()
                    .map(AoristQuestion::getId).toList();
            assertThat(originalOrder).hasSize(7);
            var questionId=first.currentQuestion().id();
            practice.answer(first.id(),new AnswerRequest(questionId,"пих",null));
            second=practice.next(first.id(),new QuestionRequest(questionId));

            var repository=app.getBean(AoristVerbRepository.class);
            var verbId=repository.findForExport("bg-aorist-core-40").stream()
                    .filter(v->v.getExternalId().equals("bgaor-036")).findFirst().orElseThrow().getId();
            var verbs=app.getBean(AoristVerbService.class);
            var verb=verbs.get(verbId);
            var json=app.getBean(AoristJson.class);
            var edited=(ObjectNode)json.tree(json.write(verb.entry()));
            ((ObjectNode)edited.path("forms")).putArray("1sg").add("променена форма");
            verbs.update(verbId,new AoristDtos.Request(verb.datasetId(),verb.version(),edited,null));
        }
        try(var app=open(url)) {
            var practice=app.getBean(AoristPracticeService.class);
            assertThat(practice.current(first.id())).isEqualTo(second);
            assertThat(practice.start(request)).isEqualTo(second);
            assertThat(app.getBean(AoristQuestionRepository.class).findBySessionIdOrderByPositionAsc(first.id()).stream()
                    .map(AoristQuestion::getId).toList()).isEqualTo(originalOrder);
            assertThat(practice.answer(first.id(),new AnswerRequest(first.currentQuestion().id(),"пих",null))).isEqualTo(second);
            var graded=practice.answer(first.id(),new AnswerRequest(second.currentQuestion().id(),"ядох",null));
            assertThat(graded.currentQuestion().feedback().outcome()).isEqualTo(AoristOutcome.CORRECT);
            assertThat(graded.currentQuestion().feedback().completedSentenceBg()).isEqualTo("Вчера на обяд аз ядох супа с хляб.");
            assertThat(graded.currentQuestion().feedback().acceptedAnswers()).containsExactly("ядох");
            assertThat(app.getBean(AoristAttemptRepository.class).count()).isEqualTo(2);
        }
    }
    private SessionResponse submit(AoristPracticeService service,SessionResponse state,String answer) {
        UUID option=state.settings().exerciseType()==AoristExerciseType.TYPED?null:state.currentQuestion().options().stream()
                .filter(o->o.text().equals(answer)).findFirst().orElseThrow().optionId();
        return service.answer(state.id(),new AnswerRequest(state.currentQuestion().id(),option==null?answer:null,option));
    }
    @Test
    void cleanContextImportAndItsReceiptSurviveRestart() throws Exception {
        String url="jdbc:h2:file:"+directory.resolve("context-import").toString().replace('\\','/')+";WRITE_DELAY=0";
        var file=new MockMultipartFile("file","context.json","application/json",
                Files.readAllBytes(Path.of("learning-materials/aorist/bulgarian_aorist_context.json")));
        UUID importId;
        try(var app=open(url, false)) {
            var imports=app.getBean(AoristImportService.class);
            var verbs=imports.preview(new MockMultipartFile("file","core.json","application/json",
                    Files.readAllBytes(Path.of("learning-materials/aorist/bulgarian_aorist_40.json"))));
            imports.confirm(new AoristDtos.ConfirmRequest(verbs.importId(),UUID.randomUUID(),
                    verbs.entries().stream().map(e->new AoristDtos.Selection(e.externalId(),e.expectedVersion())).toList(),false));
            var context=app.getBean(AoristContextImportService.class);
            var preview=context.preview(file);
            importId=preview.importId();
            assertThat(preview.newExercises()).isEqualTo(40);
            assertThat(preview.unchanged()).isZero();
            assertThat(context.confirm(importId).total()).isEqualTo(40);
        }
        try(var app=open(url, true)) {
            var context=app.getBean(AoristContextImportService.class);
            assertThat(context.confirm(importId).added()).isEqualTo(40);
            assertThat(context.preview(file).unchanged()).isEqualTo(40);
            var practice=app.getBean(AoristPracticeService.class);
            var settings=practice.settings(null,AoristExerciseType.CONTEXT_TYPED,null,null,null,null,null,null);
            assertThat(practice.availability(settings).eligibleQuestions()).isEqualTo(40);
            var state=practice.start(new StartRequest(UUID.randomUUID(),null,AoristExerciseType.CONTEXT_TYPED,
                    null,null,null,null,null,null));
            assertThat(state.totalQuestions()).isEqualTo(10);
        }
    }
    private ConfigurableApplicationContext open(String url) { return open(url, true); }
    private ConfigurableApplicationContext open(String url, boolean pilotEnabled) {
        return new SpringApplicationBuilder(BulgariantrainerApplication.class).profiles("test").web(WebApplicationType.NONE)
                .run("--spring.datasource.url="+url,"--spring.main.banner-mode=off","--training.aorist.random-seed=42",
                        "--training.aorist.context.bundled-pilot-enabled="+pilotEnabled);
    }
}

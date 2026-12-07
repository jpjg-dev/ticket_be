package com.jipi.ticket_ledger.architecture;

import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

class LayerDependencyTest {

    private static final JavaClasses APPLICATION_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.jipi.ticket_ledger");

    @Test
    void applicationDoesNotDependOnInfrastructureOrPresentation() {
        noClasses()
                .that().resideInAPackage("..application..")
                .should().dependOnClassesThat()
                .resideInAnyPackage("..infrastructure..", "..presentation..")
                .check(APPLICATION_CLASSES);
    }

    @Test
    void domainDoesNotDependOnOuterLayers() {
        noClasses()
                .that().resideInAPackage("..domain..")
                .should().dependOnClassesThat()
                .resideInAnyPackage("..application..", "..infrastructure..", "..presentation..")
                .check(APPLICATION_CLASSES);
    }

    // #102: 예약·좌석의 확정·취소·만료·해제는 ReservationGroup 의 연쇄 전이 메서드(confirmWith/cancelWith/expireWith/
    // expireWithSkippingBroken)만 부른다. 서비스·초기 데이터가 직접 부르면 좌석 book/release/releaseBooked 선택이 다시 흩어진다.
    @Test
    void reservationAndSeatTransitionsOnlyFromReservationGroup() {
        noClasses()
                .that().resideOutsideOfPackages("..reservation.domain..", "..seat.domain..")
                .should().callMethod(Seat.class, "book")
                .orShould().callMethod(Seat.class, "release")
                .orShould().callMethod(Seat.class, "releaseBooked")
                .orShould().callMethod(Reservation.class, "confirm")
                .orShould().callMethod(Reservation.class, "expire")
                .orShould().callMethod(Reservation.class, "cancel", java.time.Instant.class)
                .check(APPLICATION_CLASSES);
    }
}

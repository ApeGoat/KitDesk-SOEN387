package com.kitdesk.service;

import com.kitdesk.domain.CategoryCode;
import com.kitdesk.domain.DomainRuleViolation;
import com.kitdesk.domain.EquipmentModel;
import com.kitdesk.domain.Reservation;
import com.kitdesk.domain.Unit;
import com.kitdesk.repository.CategoryRepository;
import com.kitdesk.repository.EquipmentModelRepository;
import com.kitdesk.repository.ReservationRepository;
import com.kitdesk.repository.UnitRepository;
import com.kitdesk.service.Views.CategoryView;
import com.kitdesk.service.Views.ModelView;
import com.kitdesk.service.Views.UnitView;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Read-only catalogue: categories, models and units with their occupied dates. Any logged-in user. */
@Service
@Transactional(readOnly = true)
public class CatalogueService {

    private final CategoryRepository categories;
    private final EquipmentModelRepository models;
    private final UnitRepository units;
    private final ReservationRepository reservations;
    private final Clock clock;

    public CatalogueService(CategoryRepository categories, EquipmentModelRepository models,
                            UnitRepository units, ReservationRepository reservations, Clock clock) {
        this.clock = clock;
        this.categories = categories;
        this.models = models;
        this.units = units;
        this.reservations = reservations;
    }

    public List<CategoryView> listCategories() {
        return categories.findAllByOrderByIdAsc().stream().map(CategoryView::of).toList();
    }

    /** All models, or only one category's if {@code category} is given. */
    public List<ModelView> listModels(CategoryCode category) {
        List<EquipmentModel> found = category == null
                ? models.findAllWithCategory()
                : models.findByCategoryCode(category);
        return found.stream().map(m -> ModelView.of(m, models.countUnits(m))).toList();
    }

    /**
     * A model's units, each with the dates it is occupied (RESERVED or PICKED_UP bookings only),
     * including out-of-service units ({@code inService = false}) so staff can still see them.
     *
     * @throws DomainRuleViolation NOT_FOUND if no model has this id
     */
    public List<UnitView> listUnits(String modelId) {
        return listUnits(modelId, null, null);
    }

    /**
     * Same, optionally keeping only the units that could be booked for every day from
     * {@code availableFrom} to {@code availableTo}: in service and not occupied
     * ({@link Unit#isAvailable}, the rule booking uses). Both dates or neither; the range must be
     * one a booking could have (today or later, at most 10 days). Without dates the answer is
     * exactly what it was before the filter existed.
     *
     * @throws DomainRuleViolation INVALID_REQUEST for one date alone or a range no booking could have
     */
    public List<UnitView> listUnits(String modelId, LocalDate availableFrom, LocalDate availableTo) {
        LocalDate today = LocalDate.now(clock);
        boolean filter = availableFrom != null || availableTo != null;
        if (filter) {
            if (availableFrom == null || availableTo == null) {
                throw new DomainRuleViolation(ErrorCatalog.INVALID_REQUEST,
                        "Send availableFrom and availableTo together, or neither.");
            }
            try {
                Reservation.checkWindow(availableFrom, availableTo, today);
            } catch (DomainRuleViolation e) {
                throw new DomainRuleViolation(ErrorCatalog.INVALID_REQUEST, e.getMessage()
                        .replace("startDate", "availableFrom").replace("endDate", "availableTo")
                        .replace("A reservation covers", "The range can cover"));
            }
        }
        EquipmentModel model = models.findByPublicId(modelId).orElseThrow(
                () -> new DomainRuleViolation(ErrorCatalog.NOT_FOUND, "No model has the id " + modelId + "."));
        List<UnitView> result = new ArrayList<>();
        for (Unit u : units.findByModelOrderByAssetTagAsc(model)) {
            List<Reservation> active = reservations.findActiveByUnit(u);
            if (!filter || u.isAvailable(availableFrom, availableTo, today, active)) {
                result.add(UnitView.of(u, active, today));
            }
        }
        return result;
    }
}
